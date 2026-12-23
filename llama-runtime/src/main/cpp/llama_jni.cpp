// JNI bridge to llama.cpp.
//
// Deliberately small: load a GGUF, format a chat turn with the model's own
// template, stream tokens back to Kotlin, and stop when asked. Everything else
// — which model, what context, what the answer is used for — lives above this
// layer, where it can be tested without a device.

#include <jni.h>
#include <android/log.h>
#include <sys/resource.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define LOG_TAG "llama_jni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

/** How many recent tokens the repetition penalty looks back over. */
constexpr int32_t PENALTY_LAST_N = 64;

/** Matches contextParams.n_batch in nativeLoad — how much prompt gets decoded per llama_decode call. */
constexpr int32_t BATCH_SIZE = 512;
/** A shared prefix shorter than this is not worth a state copy (see Session::prefixState). */
constexpr size_t MIN_PREFIX_SNAPSHOT_TOKENS = 32;

/**
 * Best-effort: ask the scheduler to favour this thread.
 *
 * ggml's worker threads inherit the nice value of whichever thread creates
 * them, so raising it here before decoding propagates to the pool. A phone
 * will still throttle and the OS may refuse the request outright — hence
 * "best-effort" rather than a guarantee, and hence no failure path: inference
 * at normal priority is slower, not broken.
 */
void raiseThreadPriority() {
    if (setpriority(PRIO_PROCESS, 0, -8) != 0) {
        LOGI("could not raise thread priority; continuing at default");
    }
}

// The only channel a load failure's actual reason reaches Kotlin through —
// every existing load path (nativeLoad, nativeLoadEmbeddingModel) already
// logged this same text via LOGE, but only to logcat, unreachable from a
// phone with no adb. nativeLastLoadError() below is what lets
// the app log show *why* a GGUF failed to load instead of a generic
// "check it is a valid GGUF".
std::mutex g_lastErrorMutex;
std::string g_lastError;

void setLastError(const std::string &text) {
    std::lock_guard<std::mutex> lock(g_lastErrorMutex);
    g_lastError = text;
}

// llama.cpp typically logs a *specific* cause first (an unsupported
// architecture, a bad magic number, ...) and then a generic wrapper message
// ("llama_model_load_from_file_impl: failed to load model") right after it,
// from an outer function that has no idea what actually went wrong further
// down. Overwriting on every ERROR-level line — what setLastError() does —
// keeps only that last, useless wrapper text once a load actually fails.
// Appending instead keeps the whole sequence, in order, so the specific
// cause is still there for the app log to show, not just
// the outermost "something failed" line.
void appendLastError(const std::string &text) {
    std::lock_guard<std::mutex> lock(g_lastErrorMutex);
    if (!g_lastError.empty()) g_lastError += "\n";
    g_lastError += text;
}

std::string getLastError() {
    std::lock_guard<std::mutex> lock(g_lastErrorMutex);
    return g_lastError;
}

void logCallback(ggml_log_level level, const char *text, void *) {
    if (level >= GGML_LOG_LEVEL_ERROR) {
        LOGE("%s", text);
        appendLastError(text);
    }
}

struct Session {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    std::atomic<bool> cancelled{false};
    // What nativeLoad configured the context with — nativeGenerateT5 needs
    // this to restore n_threads_batch after temporarily forcing it to 1 for
    // the encoder pass (see that function's own comment for why).
    int32_t threads = 1;

    // Set by nativeLoadMmproj, once, after nativeLoad — null for every model
    // without a downloaded projector file, which is every model until a
    // catalog entry actually declares one. A model with no vision support at
    // all (nullptr mmproj) behaves exactly as it always did; nothing here
    // changes the plain-text path.
    mtmd_context *mctx = nullptr;
    // LoRA adapters applied on top of the weights by nativeSetLoraAdapters,
    // in the order given. Freed with the model (llama.cpp frees adapters
    // still attached to it in llama_model_free), or here when replaced.
    std::vector<llama_adapter_lora *> loras;
    // Tokens actually resident in the KV cache after the last successful
    // call — the prompt tokens that were decoded plus whatever generated
    // tokens were themselves decoded back in. Compared against the next
    // call's prompt to reuse the shared prefix instead of redecoding it.
    std::vector<llama_token> cachedTokens;

    // Last turn's timings, reported through nativeLastTurnStats. Prompt
    // processing and token generation are separate costs with separate
    // causes, and on-device they have differed by two orders of magnitude
    // within one session — a single "how long did the answer take" number
    // cannot tell a large prompt at a normal rate from a small one at a
    // collapsed rate, nor show whether prefix reuse is doing anything.
    int32_t promptTokens = 0;
    int32_t reusedTokens = 0;
    // Set when the last turn's prefix trim was refused (see nativeGenerate) and the whole state was cleared instead.
    bool stateReset = false;
    // For models whose memory cannot trim a prefix (Qwen3.5's linear
    // attention, Mamba, LFM2): a copy of sequence 0's state taken right after
    // the first prefixTokens.size() tokens of a prompt -- the part two
    // consecutive prompts shared, typically the system prompt and the start
    // of the user turn. A later prompt that starts with exactly those tokens
    // restores this copy (milliseconds) instead of decoding them again (on a
    // Snapdragon 685, ~2.5 s for TravelModel's 71-token prefix at 29 tok/s).
    std::vector<uint8_t> prefixState;
    std::vector<llama_token> prefixTokens;
    int32_t decodedTokens = 0;
    int64_t prefillMs = 0;
    int64_t decodeMs = 0;

    // What applyChatTemplate() actually did for this session's last turn,
    // surfaced to Kotlin so it reaches the in-app log. Session-local rather
    // than a shared global: Compare mode can run more than one local
    // candidate's generate() at once (each with its own Session), and a
    // global would have one candidate's outcome silently overwritten by
    // another's mid-flight — the log would report whichever candidate
    // happened to finish applying its template last, not the one actually
    // being asked about, which made this diagnostic string actively
    // misleading rather than merely unhelpful.
    std::string lastTemplateInfo = "not attempted yet";
};

int64_t nowMs() {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

std::string toStdString(JNIEnv *env, jstring value) {
    if (value == nullptr) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string result(chars != nullptr ? chars : "");
    if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
    return result;
}

int utf8SequenceLength(unsigned char leadByte) {
    if ((leadByte & 0x80) == 0x00) return 1;
    if ((leadByte & 0xE0) == 0xC0) return 2;
    if ((leadByte & 0xF0) == 0xE0) return 3;
    if ((leadByte & 0xF8) == 0xF0) return 4;
    return 1; // not a valid lead byte; treat as complete so we don't buffer forever
}

/**
 * True once the trailing bytes of `s` are not sitting mid-way through a
 * multi-byte UTF-8 codepoint.
 *
 * llama_token_to_piece returns a token's raw bytes, and a BPE token boundary
 * routinely lands inside a multi-byte codepoint for non-Latin scripts —
 * Cyrillic is 2 bytes per character in UTF-8, so a single token's piece can
 * be exactly the first byte of a letter with the continuation byte arriving
 * only in the next token. Handing that half-codepoint straight to
 * NewStringUTF produces invalid modified UTF-8, and ART treats that as a
 * fatal abort rather than a catchable exception — the whole process dies,
 * which is what "typed a Russian prompt and it crashed" looks like from the
 * Kotlin side, since a reply in Cyrillic hits this on nearly every token.
 */
bool endsOnCompleteUtf8(const std::string &s) {
    if (s.empty()) return true;
    int back = 1;
    while (back <= 4 && back <= (int) s.size()) {
        const auto byte = (unsigned char) s[s.size() - back];
        if ((byte & 0xC0) != 0x80) return utf8SequenceLength(byte) == back;
        back++;
    }
    // No lead byte turned up in the bytes actually available. Genuinely
    // four continuation bytes with no lead byte among them (back > 4) is
    // unrecoverable — give up and let toModifiedUtf8 below deal with it.
    // A *short* buffer that ran out before reaching four (back > s.size(),
    // s.size() < 4) is not the same thing: the lead byte may simply not
    // have arrived yet in a later token, and the original version of this
    // function returned true here too — treating "not enough bytes to
    // tell" the same as "confirmed unrecoverable" — which forced an early
    // flush mid-codepoint on every short buffer, not just malformed ones.
    return (int) s.size() >= 4;
}

/**
 * Re-encodes `s` (raw bytes straight from the tokenizer, assumed complete
 * per [endsOnCompleteUtf8]) into JNI's Modified UTF-8 before it reaches
 * NewStringUTF, which aborts the whole process — not a catchable exception
 * — on anything else. [endsOnCompleteUtf8] only rules out the common case,
 * a valid multi-byte codepoint split across two BPE token pieces; it says
 * nothing about a codepoint that is not valid UTF-8 at all, which a
 * byte-fallback token from a small, undertrained multilingual model
 * (OmniTranslate generating Hebrew, a real device crash: `NewStringUTF`
 * rejected a lone 0xB9 continuation byte with no lead byte ever buffered
 * for it) can and does produce. Any byte that doesn't decode to a valid,
 * in-range, non-surrogate codepoint becomes U+FFFD; a NUL byte and any
 * codepoint above the BMP get Modified UTF-8's own encoding (0xC0 0x80,
 * and a CESU-8 surrogate pair) rather than plain UTF-8's, since that is
 * what NewStringUTF actually expects.
 */
std::string toModifiedUtf8(const std::string &s) {
    std::string out;
    out.reserve(s.size());
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        const auto lead = (unsigned char) s[i];
        uint32_t cp;
        int len;
        if ((lead & 0x80) == 0x00) {
            cp = lead;
            len = 1;
        } else if ((lead & 0xE0) == 0xC0) {
            cp = lead & 0x1F;
            len = 2;
        } else if ((lead & 0xF0) == 0xE0) {
            cp = lead & 0x0F;
            len = 3;
        } else if ((lead & 0xF8) == 0xF0) {
            cp = lead & 0x07;
            len = 4;
        } else {
            out += "\xEF\xBF\xBD"; // U+FFFD: lead byte itself is invalid
            i++;
            continue;
        }
        bool ok = i + (size_t) len <= n;
        for (int k = 1; ok && k < len; k++) {
            const auto cont = (unsigned char) s[i + (size_t) k];
            if ((cont & 0xC0) != 0x80) { ok = false; break; }
            cp = (cp << 6) | (cont & 0x3F);
        }
        static constexpr uint32_t MIN_FOR_LEN[5] = {0, 0, 0x80, 0x800, 0x10000};
        if (!ok || cp < MIN_FOR_LEN[len] || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            out += "\xEF\xBF\xBD"; // U+FFFD: malformed, overlong, or a lone surrogate
            i++;
            continue;
        }
        if (cp == 0) {
            out += "\xC0\x80"; // Modified UTF-8's own NUL encoding
        } else if (cp <= 0xFFFF) {
            out.append(s, i, (size_t) len); // already valid 1-3 byte UTF-8, identical in Modified UTF-8
        } else {
            // Above the BMP: CESU-8 — a UTF-16 surrogate pair, each
            // surrogate encoded as its own 3-byte sequence.
            const uint32_t v = cp - 0x10000;
            const uint32_t hi = 0xD800 + (v >> 10);
            const uint32_t lo = 0xDC00 + (v & 0x3FF);
            for (const uint32_t su : {hi, lo}) {
                out += (char) (0xE0 | (su >> 12));
                out += (char) (0x80 | ((su >> 6) & 0x3F));
                out += (char) (0x80 | (su & 0x3F));
            }
        }
        i += (size_t) len;
    }
    return out;
}

std::string pieceOf(const llama_vocab *vocab, llama_token token) {
    char buffer[256];
    const int32_t written = llama_token_to_piece(vocab, token, buffer, sizeof(buffer), 0, true);
    if (written < 0) {
        std::vector<char> larger(-written);
        const int32_t retried =
            llama_token_to_piece(vocab, token, larger.data(), (int32_t) larger.size(), 0, true);
        return retried > 0 ? std::string(larger.data(), retried) : std::string();
    }
    return std::string(buffer, written);
}

/**
 * The last-resort layout, for a GGUF that carries no usable chat template.
 *
 * Deliberately not a plain `system + "\n\n" + user` concatenation, which is
 * what this used to be. With no turn markers of any kind, an
 * instruction-tuned model is simply a text completer over whatever it was
 * handed — and what it was handed is this app's labelled context document.
 * Observed on a real device, twice: asked "Конкретные рецепты" it replied
 * " для одного из этих вариантов..." — finishing the user's own sentence —
 * and then reproduced `[SYSTEM]` and `[CONVERSATION]` sections of its own,
 * inventing an `[ASSISTANT_MESSAGE]` label to write under. It was
 * continuing the document, exactly as a completion model should, because
 * nothing in the text said a turn had ended and its own had begun.
 *
 * The Alpaca-style headers below are heavily represented in instruction
 * tuning data across model families, and the trailing "### Response:" is
 * the part that matters: an explicit, unambiguous "your turn starts here"
 * that a completion model has something to continue *from*.
 */
std::string genericInstructScaffold(const std::string &system, const std::string &user) {
    std::string out;
    if (!system.empty()) out += system + "\n\n";
    out += "### Instruction:\n" + user + "\n\n### Response:\n";
    return out;
}

/**
 * Gemma's own turn markers, applied directly rather than through
 * llama_chat_apply_template() — for when the GGUF's template is
 * recognizably Gemma's (see [looksLikeGemmaTemplate]) but minja, llama.cpp's
 * bundled jinja engine, fails to execute it. Observed repeatedly on-device
 * with gemma-4-e4b-it-q4's real template (18810 chars — Gemma's official
 * template does real work: tool calls, multi-turn history, a `raise_exception`
 * a system-role message trips): both the system+user attempt AND the
 * system-folded-into-user retry below returned an error, on every single
 * turn of a real conversation, not as an occasional fluke. Falling through
 * to [genericInstructScaffold] at that point was a severe, silent quality
 * regression for a model this catalog leans on heavily — its own Alpaca-
 * style "### Instruction:/### Response:" headers are not part of what
 * Gemma was trained to recognise as a turn boundary, and a full assembled
 * conversation document handed to it with no turn markers it understands
 * produces exactly the "answers as if it has no memory of this
 * conversation" failure this exists to avoid: the model has no way to tell
 * which part of that wall of text is the live question versus quoted
 * history, so it answers as if none of it were there. Gemma's own markers
 * are simple and require no jinja execution at all — this is what the
 * model actually saw during training, applied directly instead of through
 * a template engine that has already failed once on this exact GGUF.
 *
 * Gemma 1–3 only. Gemma 4 changed its markers — see [gemma4Scaffold]; this
 * scaffold was being applied to it, which is wrong.
 */
std::string gemmaScaffold(const std::string &system, const std::string &user) {
    const std::string merged = system.empty() ? user : system + "\n\n" + user;
    return "<start_of_turn>user\n" + merged + "<end_of_turn>\n<start_of_turn>model\n";
}

/**
 * Gemma 4 dropped Gemma 1–3's `<start_of_turn>`/`<end_of_turn>` for
 * `<|turn>role` … `<turn|>` (llama.cpp's own common/chat.cpp,
 * common_chat_params_init_gemma4, at the tag this build pins) and gained a
 * real system role. llama_chat_apply_template — the legacy, non-jinja
 * formatter this file uses — has no Gemma 4 entry at that tag, so every
 * Gemma 4 turn lands here. Handing it [gemmaScaffold] instead fed it
 * markers it was never trained on, tokenized as plain text (real device
 * log: gemma-4-e4b-it-q4, "present but FAILED to apply", every turn).
 */
std::string gemma4Scaffold(const std::string &system, const std::string &user) {
    std::string out;
    if (!system.empty()) out += "<|turn>system\n" + system + "<turn|>\n";
    out += "<|turn>user\n" + user + "<turn|>\n<|turn>model\n";
    return out;
}

bool looksLikeGemma4Template(const char *tmpl) {
    return tmpl != nullptr && std::string(tmpl).find("<|turn>") != std::string::npos;
}

bool isGemma4Architecture(llama_model *model) {
    char buf[64];
    const int32_t len = llama_model_meta_val_str(model, "general.architecture", buf, sizeof(buf));
    return len > 0 && std::string(buf, len).rfind("gemma4", 0) == 0;
}

/**
 * A template failing to *execute* does not mean its source vanished —
 * llama_model_chat_template() still returns the raw jinja text, which for
 * every Gemma release still contains its turn markers as string literals
 * even where the surrounding control flow (tool-call handling, the
 * system-role rejection mentioned above) is what actually broke. Checking
 * for one of those literals is a cheap, reliable way to recognise "this is
 * a Gemma-family GGUF" without needing the jinja engine to have succeeded
 * at anything first.
 */
bool looksLikeGemmaTemplate(const char *tmpl) {
    return tmpl != nullptr && std::string(tmpl).find("<start_of_turn>") != std::string::npos;
}

/**
 * A second, independent way to recognise a Gemma-family model, alongside
 * [looksLikeGemmaTemplate] — this one via the GGUF's own declared
 * architecture rather than sniffing the jinja source for a literal
 * substring. "general.architecture" is standard GGUF metadata every valid
 * conversion carries, so this holds regardless of how a given release
 * happens to spell its turn markers inside the template text, or whether
 * that text wraps them in template logic this string search wouldn't catch.
 */
bool isGemmaArchitecture(llama_model *model) {
    char buf[64];
    const int32_t len = llama_model_meta_val_str(model, "general.architecture", buf, sizeof(buf));
    if (len <= 0) return false;
    const std::string arch(buf, len);
    return arch.rfind("gemma", 0) == 0; // covers gemma, gemma2, gemma3, gemma4, ...
}

/**
 * Formats the turn with the template baked into the GGUF. Gemma, Qwen and
 * Llama each want a different layout, and feeding a raw prompt to an
 * instruction-tuned model produces confident nonsense — the model answers a
 * question it was never asked to answer in that form.
 *
 * Takes the whole [Session], not just its model, so the outcome is recorded
 * on [Session::lastTemplateInfo] — see that field's own comment for why this
 * must not be a shared global.
 */
std::string applyChatTemplate(Session *session, const std::string &system, const std::string &user) {
    llama_model *model = session->model;
    const char *tmpl = llama_model_chat_template(model, nullptr);
    if (tmpl == nullptr && isGemma4Architecture(model)) {
        session->lastTemplateInfo = "MISSING in GGUF — Gemma 4 architecture, using its <|turn> markers";
        return gemma4Scaffold(system, user);
    }
    if (tmpl == nullptr) {
        // Not a warning to shrug at: without the model's own turn markers
        // the answer quality drop is severe and looks like the model being
        // bad rather than the prompt being malformed. Recorded so it shows
        // up in the app's own log next to the load line, not just logcat.
        session->lastTemplateInfo = "MISSING in GGUF — falling back to a generic instruct scaffold";
        LOGE("no chat template in this GGUF; using the generic instruct scaffold");
        return genericInstructScaffold(system, user);
    }

    // Checked before the legacy formatter, not after it fails: it has no
    // Gemma 4 entry, and a heuristic match on some other marker the jinja
    // source quotes would format the turn wrong without failing.
    if (looksLikeGemma4Template(tmpl) || isGemma4Architecture(model)) {
        session->lastTemplateInfo = "Gemma 4 <|turn> markers (not in llama.cpp's built-in formatter)";
        return gemma4Scaffold(system, user);
    }

    std::vector<llama_chat_message> messages;
    if (!system.empty()) messages.push_back({"system", system.c_str()});
    messages.push_back({"user", user.c_str()});

    std::vector<char> buffer(user.size() + system.size() + 2048);
    int32_t written = llama_chat_apply_template(
        tmpl, messages.data(), messages.size(), true, buffer.data(), (int32_t) buffer.size());
    if (written > (int32_t) buffer.size()) {
        buffer.resize(written);
        written = llama_chat_apply_template(
            tmpl, messages.data(), messages.size(), true, buffer.data(), (int32_t) buffer.size());
    }
    if (written <= 0) {
        // Some templates reject a system message. Retry the user turn alone
        // — but against the template still, not by giving up on it: the old
        // code recursed into a path that returned the raw string when that
        // second attempt also failed, silently losing the turn markers.
        if (!system.empty()) {
            const std::string merged = system + "\n\n" + user;
            llama_chat_message userOnly[] = {{"user", merged.c_str()}};
            buffer.assign(merged.size() + 2048, '\0');
            written = llama_chat_apply_template(
                tmpl, userOnly, 1, true, buffer.data(), (int32_t) buffer.size());
            if (written > 0) {
                session->lastTemplateInfo = "applied (system folded into the user turn)";
                return std::string(buffer.data(), written);
            }
        }
        if (looksLikeGemmaTemplate(tmpl) || isGemmaArchitecture(model)) {
            session->lastTemplateInfo = "present but FAILED to apply — using Gemma's own turn markers directly";
            LOGE("chat template present but llama_chat_apply_template failed; applying Gemma's markers directly");
            return gemmaScaffold(system, user);
        }
        session->lastTemplateInfo = "present but FAILED to apply — falling back to a generic instruct scaffold";
        LOGE("chat template present but llama_chat_apply_template failed; using the generic scaffold");
        return genericInstructScaffold(system, user);
    }
    std::string prompt(buffer.data(), written);
    // Qwen 3 / 3.5 templates switch thinking with enable_thinking, which the legacy formatter above
    // cannot pass: the model then sometimes thinks for hundreds of tokens before answering (Qwen 3.5
    // 0.8B spent all 640 tokens of a travel answer inside <think>). An empty think block is what the
    // template itself writes with thinking off, the small Qwen 3.5 models' default.
    if (strstr(tmpl, "enable_thinking") != nullptr && strstr(tmpl, "<think>") != nullptr &&
        prompt.size() >= 10 && prompt.compare(prompt.size() - 10, 10, "assistant\n") == 0) {
        prompt += "<think>\n\n</think>\n\n";
        session->lastTemplateInfo = "applied (thinking off)";
        return prompt;
    }
    session->lastTemplateInfo = "applied";
    return prompt;
}

struct DecodeLoopResult {
    int32_t produced = 0;
    std::vector<llama_token> generatedTokens;
};

/**
 * The token-by-token sampling loop, shared by the plain-text and
 * image-attached generation paths — everything after the prompt (or prompt
 * + image) is already resident in the KV cache is identical between them.
 * `used` is how many KV positions are already filled going in.
 */
DecodeLoopResult runDecodeLoop(
    JNIEnv *env, Session *session, jobject callback, jmethodID onToken,
    int32_t maxTokens, float temperature, float topP, int32_t topK, float repeatPenalty,
    uint32_t used, uint32_t contextSize) {

    // Without a repetition penalty, a small quantized model that starts
    // echoing a phrase has nothing pushing it out of the loop — top-k/top-p
    // still rate the repeated token highly, so it keeps winning. That
    // matches degenerating/repeating output seen on-device far better than
    // any single-turn decoding bug does, and left unchecked it runs the
    // decode loop out to maxTokens instead of stopping, which is what a long
    // hang before "no response" looks like from the Kotlin side.
    llama_sampler *sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(sampler, llama_sampler_init_penalties(
        llama_vocab_n_tokens(session->vocab), PENALTY_LAST_N, repeatPenalty, 0.0f, 0.0f));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(topK));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(topP, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    DecodeLoopResult result;
    // Bytes held back because they end mid-codepoint — see endsOnCompleteUtf8.
    std::string pendingUtf8;
    while (result.produced < maxTokens && used + 1 < contextSize) {
        if (session->cancelled.load()) break;

        llama_token token = llama_sampler_sample(sampler, session->ctx, -1);
        if (llama_vocab_is_eog(session->vocab, token)) break;

        pendingUtf8 += pieceOf(session->vocab, token);
        if (!pendingUtf8.empty() && endsOnCompleteUtf8(pendingUtf8)) {
            jstring value = env->NewStringUTF(toModifiedUtf8(pendingUtf8).c_str());
            env->CallVoidMethod(callback, onToken, value);
            env->DeleteLocalRef(value);
            pendingUtf8.clear();
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                break;
            }
        }

        if (llama_decode(session->ctx, llama_batch_get_one(&token, 1)) != 0) break;
        result.generatedTokens.push_back(token);
        result.produced++;
        used++;
    }

    llama_sampler_free(sampler);
    return result;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeSystemInfo(JNIEnv *env, jobject) {
    return env->NewStringUTF(llama_print_system_info());
}

/**
 * Where the last turn's time actually went.
 *
 * Prompt processing and token generation are separate costs. On a real
 * device a 339-character prompt reached its first token in 4.6 seconds
 * while a 3334-character one produced nothing in 462 — from the outside
 * both are just "slow", and a rate collapse, a large prompt, and prefix
 * reuse quietly not working are indistinguishable without these numbers.
 * `reused` in particular is the direct answer to whether the KV-cache
 * prefix match in nativeGenerate is doing anything across turns.
 */
JNIEXPORT jstring JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeLastTurnStats(JNIEnv *env, jobject, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return env->NewStringUTF("no session");

    const int32_t prefilled = session->promptTokens - session->reusedTokens;
    char buffer[400];
    snprintf(
        buffer, sizeof(buffer),
        "prompt %d tok (%d reused from the last turn%s), prefill %d tok in %lldms (%.1f tok/s); "
        "generated %d tok in %lldms (%.1f tok/s)",
        session->promptTokens, session->reusedTokens,
        !session->stateReset ? ""
            : session->reusedTokens > 0 ? "; restored from the saved prefix state: this model's memory cannot trim a prefix"
            : "; state cleared: this model's memory cannot trim a prefix",
        prefilled, (long long) session->prefillMs,
        session->prefillMs > 0 ? prefilled * 1000.0 / (double) session->prefillMs : 0.0,
        session->decodedTokens, (long long) session->decodeMs,
        session->decodeMs > 0 ? session->decodedTokens * 1000.0 / (double) session->decodeMs : 0.0);
    return env->NewStringUTF(buffer);
}

/**
 * Whether this model's own chat template was found and used for the last
 * turn — the difference between the model answering a question and merely
 * continuing this app's prompt as prose, which is invisible from Kotlin and
 * was previously invisible in the log too.
 */
JNIEXPORT jstring JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeChatTemplateInfo(JNIEnv *env, jobject, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->model == nullptr) return env->NewStringUTF("no model");
    const char *tmpl = llama_model_chat_template(session->model, nullptr);
    const std::string state = tmpl == nullptr
        ? "absent from this GGUF"
        : "present (" + std::to_string(strlen(tmpl)) + " chars)";
    return env->NewStringUTF((state + "; last turn: " + session->lastTemplateInfo).c_str());
}

JNIEXPORT jlong JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeLoad(
    JNIEnv *env, jobject, jstring modelPath, jint contextTokens, jint threads, jboolean mapWeights) {
  try {
    static std::atomic<bool> backendReady{false};
    if (!backendReady.exchange(true)) {
        llama_backend_init();
        llama_log_set(logCallback, nullptr);
    }

    const std::string path = toStdString(env, modelPath);

    llama_model_params modelParams = llama_model_default_params();
    // No GPU offload: Android GPU backends are per-vendor and this build has to
    // run everywhere. CPU with the right ARM flags is what makes it usable.
    modelParams.n_gpu_layers = 0;
    // mmap rather than reading the weights into the heap: a 3 GB model is then
    // paged in on demand and, more importantly, evictable under pressure —
    // which is what keeps Android from killing the app while it loads.
    // Off (an experiment, see Settings.mapModelWeights): read into the app's
    // own memory instead -- with CPU repacking, mapped pages and the repacked
    // copy are otherwise the same weights counted twice.
    modelParams.load_mode = mapWeights ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;

    llama_model *model = llama_model_load_from_file(path.c_str(), modelParams);
    if (model == nullptr) {
        LOGE("failed to load model from %s", path.c_str());
        return 0;
    }

    llama_context_params contextParams = llama_context_default_params();
    // Defensive: a zero, negative, or unreasonable value here should not be
    // trusted at this boundary, whatever the Kotlin side currently clamps to
    // — a negative jint cast straight to uint32_t wraps to billions, which
    // llama_init_from_model then tries to allocate and crashes on.
    const int32_t clampedContextTokens = std::min(std::max(contextTokens, 512), 32768);
    contextParams.n_ctx = (uint32_t) clampedContextTokens;
    // Larger batches process the prompt in fewer passes at the cost of memory
    // during that phase — a good trade on a device with RAM to spare.
    contextParams.n_batch = BATCH_SIZE;
    contextParams.n_threads = threads;
    contextParams.n_threads_batch = threads;
    // llama_context_default_params() leaves this false — fine for every
    // decoder-only chat model this function loads, but an encoder-decoder
    // (T5-family, MADLAD-400) needs its own encoder pass's output actually
    // extracted: llama_encode()'s T5 branch only populates the
    // cross-attention state (cross.v_embd / cross.n_enc / cross.seq_ids_enc)
    // the decoder later reads from when its embd output tensor is non-null,
    // which requires this flag. Left false, that branch is silently skipped
    // — the decoder then cross-attends against empty/stale state, which is
    // exactly the kind of invariant a ggml assertion trips on (observed on a
    // real device as SIGILL/ILL_ILLOPC, not a plain segfault). Checked on
    // the model rather than nativeHasEncoder(handle) because the context —
    // and therefore a handle — doesn't exist yet at this point; scoped to
    // T5 models only since every other caller of nativeLoad doesn't need
    // the extra extraction cost.
    if (llama_model_has_encoder(model)) {
        contextParams.embeddings = true;
    }

    llama_context *ctx = llama_init_from_model(model, contextParams);
    if (ctx == nullptr) {
        LOGE("failed to create context");
        llama_model_free(model);
        return 0;
    }

    auto *session = new Session();
    session->model = model;
    session->ctx = ctx;
    session->vocab = llama_model_get_vocab(model);
    session->threads = threads;
    LOGI("loaded %s, n_ctx=%u, threads=%d", path.c_str(), llama_n_ctx(ctx), threads);
    return reinterpret_cast<jlong>(session);
  } catch (const std::exception &e) {
    // A C++ exception (std::bad_alloc from an allocation failure during
    // loading, most plausibly — a multi-GB GGUF is exactly where an OOM
    // condition is likeliest to surface as an actual throw rather than the
    // OS just killing the process outright) crossing back out into JNI is
    // undefined behaviour and normally calls std::terminate(), aborting the
    // whole app with no Kotlin-catchable exception and no log line at all.
    // Catching it here at the boundary turns that into an ordinary "failed
    // to load" (0), the same outcome nativeLoad already reports for a plain
    // llama_model_load_from_file failure — this is not a fix for every
    // native crash (a segfault or an assertion failure inside ggml itself
    // still kills the process outright; neither is a C++ exception, and no
    // amount of try/catch anywhere can intercept either one), just for the
    // specific class of failure that actually is one.
    LOGE("nativeLoad: exception: %s", e.what());
    return 0;
  } catch (...) {
    LOGE("nativeLoad: unknown exception");
    return 0;
  }
}

/**
 * Loads a GGUF as an embedding model rather than a chat model: the context is
 * configured with embeddings enabled and [pooling] — instead of nativeLoad's
 * causal-generation setup. A separate function rather than a parameter added
 * to nativeLoad: this repo's chat-generation path and a one-shot embedding
 * session share nothing beyond both loading a GGUF, and every existing
 * nativeLoad call site is untouched by adding this instead of changing it.
 *
 * [pooling] is a caller-supplied `llama_pooling_type` ordinal (1=MEAN,
 * 2=CLS, 3=LAST — matching llama.h's own enum values) rather than hardcoded:
 * different embedding checkpoints are trained expecting different pooling
 * (e5-family models want mean pooling; others want the CLS token), and
 * using the wrong one for a given model does not error — it silently
 * produces vectors that still look valid while retrieval quality quietly
 * degrades, exactly the failure mode hardest to notice without a real model
 * to test against. An unrecognized value falls back to MEAN rather than
 * failing the whole load, since it is far more likely to be a caller bug
 * (or a not-yet-updated caller) than a deliberate, unsupported choice.
 *
 * The batch/context size is deliberately capped far below nativeLoad's chat
 * ceiling: embedding inputs here are one memory fact or one query, never a
 * resent multi-turn conversation, and llama.cpp requires n_batch == n_ubatch
 * for a non-causal model (see the upstream embedding example) — both sized
 * to n_ctx up front, so every call in nativeEmbed fits in one llama_decode
 * with no chunking logic to get wrong.
 */
JNIEXPORT jlong JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeLoadEmbeddingModel(
    JNIEnv *env, jobject, jstring modelPath, jint contextTokens, jint threads, jint pooling) {
  setLastError("");
  try {
    static std::atomic<bool> backendReady{false};
    if (!backendReady.exchange(true)) {
        llama_backend_init();
        llama_log_set(logCallback, nullptr);
    }

    const std::string path = toStdString(env, modelPath);

    llama_model_params modelParams = llama_model_default_params();
    modelParams.n_gpu_layers = 0;
    modelParams.load_mode = LLAMA_LOAD_MODE_MMAP;

    llama_model *model = llama_model_load_from_file(path.c_str(), modelParams);
    if (model == nullptr) {
        LOGE("nativeLoadEmbeddingModel: failed to load model from %s", path.c_str());
        return 0;
    }

    llama_context_params contextParams = llama_context_default_params();
    const int32_t clampedContextTokens = std::min(std::max(contextTokens, 128), 2048);
    contextParams.n_ctx = (uint32_t) clampedContextTokens;
    // Must equal n_ubatch for a non-causal model, and cover the whole input
    // in one call — see this function's own doc comment.
    contextParams.n_batch = (uint32_t) clampedContextTokens;
    contextParams.n_ubatch = (uint32_t) clampedContextTokens;
    contextParams.n_threads = threads;
    contextParams.n_threads_batch = threads;
    contextParams.embeddings = true;
    switch (pooling) {
        case LLAMA_POOLING_TYPE_MEAN:
        case LLAMA_POOLING_TYPE_CLS:
        case LLAMA_POOLING_TYPE_LAST:
            contextParams.pooling_type = static_cast<enum llama_pooling_type>(pooling);
            break;
        default:
            LOGE("nativeLoadEmbeddingModel: unrecognized pooling %d, falling back to MEAN", pooling);
            contextParams.pooling_type = LLAMA_POOLING_TYPE_MEAN;
            break;
    }

    llama_context *ctx = llama_init_from_model(model, contextParams);
    if (ctx == nullptr) {
        LOGE("nativeLoadEmbeddingModel: failed to create context");
        llama_model_free(model);
        return 0;
    }

    auto *session = new Session();
    session->model = model;
    session->ctx = ctx;
    session->vocab = llama_model_get_vocab(model);
    LOGI("loaded embedding model %s, n_ctx=%u, n_embd=%d, threads=%d, pooling=%d",
         path.c_str(), llama_n_ctx(ctx), llama_model_n_embd(model), threads, (int) contextParams.pooling_type);
    return reinterpret_cast<jlong>(session);
  } catch (const std::exception &e) {
    // Same reasoning as nativeLoad's own catch.
    LOGE("nativeLoadEmbeddingModel: exception: %s", e.what());
    appendLastError(e.what());
    return 0;
  } catch (...) {
    LOGE("nativeLoadEmbeddingModel: unknown exception");
    appendLastError("unknown native exception");
    return 0;
  }
}

/**
 * The most recent error-level message llama.cpp logged (or the C++
 * exception text, or the pooling/architecture reason this file itself
 * detected) during the last [nativeLoadEmbeddingModel] call — empty when
 * that call hasn't failed. This is the only way a load failure's actual
 * cause reaches a phone with no adb: everything above already logs the same
 * text via LOGE, but logcat is unreachable without a cable.
 */
JNIEXPORT jstring JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeLastLoadError(JNIEnv *env, jobject) {
    return env->NewStringUTF(getLastError().c_str());
}

/**
 * Embeds one text into a fixed-size vector using [handle]'s pooled (mean)
 * embedding output — [handle] must come from nativeLoadEmbeddingModel, not
 * nativeLoad. Batch construction follows llama.cpp's own embedding example
 * exactly (see common_batch_add/batch_decode in that project's common.cpp
 * and tools/embedding): every token in the same sequence (id 0), every
 * token's logits flag set so mean pooling has all of them to average, one
 * llama_decode, then llama_get_embeddings_seq for that sequence.
 *
 * L2-normalized before returning (llama.cpp's own default normalization in
 * that same example) — this is the normalization e5-family models expect
 * downstream, and it is what makes a plain dot product on the Kotlin side
 * equivalent to cosine similarity.
 *
 * Returns an empty array on any failure (no such session, blank input,
 * decode failure, or no pooled embeddings available) rather than throwing:
 * this is a background retrieval-quality signal, not something that should
 * ever crash a caller.
 */
JNIEXPORT jfloatArray JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeEmbed(
    JNIEnv *env, jobject, jlong handle, jstring text) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return env->NewFloatArray(0);
  try {
    const std::string input = toStdString(env, text);
    if (input.empty()) return env->NewFloatArray(0);

    std::vector<llama_token> tokens(input.size() + 64);
    int32_t count = llama_tokenize(
        session->vocab, input.c_str(), (int32_t) input.size(),
        tokens.data(), (int32_t) tokens.size(), true, true);
    if (count < 0) {
        tokens.resize(-count);
        count = llama_tokenize(
            session->vocab, input.c_str(), (int32_t) input.size(),
            tokens.data(), (int32_t) tokens.size(), true, true);
    }
    if (count <= 0) return env->NewFloatArray(0);

    const uint32_t contextSize = llama_n_ctx(session->ctx);
    if ((uint32_t) count > contextSize) count = (int32_t) contextSize;
    tokens.resize(count);

    // A fresh sequence every call: this context only ever does one-shot
    // embedding, so unlike nativeGenerate there is no shared prefix across
    // calls worth keeping in the KV cache.
    llama_memory_seq_rm(llama_get_memory(session->ctx), 0, -1, -1);

    llama_batch batch = llama_batch_init(count, 0, 1);
    for (int32_t i = 0; i < count; i++) {
        batch.token[i] = tokens[i];
        batch.pos[i] = i;
        batch.n_seq_id[i] = 1;
        batch.seq_id[i][0] = 0;
        batch.logits[i] = true; // every token contributes to mean pooling
    }
    batch.n_tokens = count;

    const int32_t decodeResult = llama_decode(session->ctx, batch);
    llama_batch_free(batch);
    if (decodeResult != 0) {
        LOGE("nativeEmbed: decode failed (%d)", decodeResult);
        return env->NewFloatArray(0);
    }

    const float *raw = llama_get_embeddings_seq(session->ctx, 0);
    if (raw == nullptr) {
        LOGE("nativeEmbed: no pooled embeddings for this context (check pooling_type)");
        return env->NewFloatArray(0);
    }

    const int32_t dimension = llama_model_n_embd(session->model);
    double sumSquares = 0.0;
    for (int32_t i = 0; i < dimension; i++) sumSquares += (double) raw[i] * raw[i];
    const double norm = std::sqrt(sumSquares);

    std::vector<float> normalized(dimension);
    for (int32_t i = 0; i < dimension; i++) {
        normalized[i] = norm > 0.0 ? (float) (raw[i] / norm) : raw[i];
    }

    jfloatArray result = env->NewFloatArray(dimension);
    env->SetFloatArrayRegion(result, 0, dimension, normalized.data());
    return result;
  } catch (const std::exception &e) {
    LOGE("nativeEmbed: exception: %s", e.what());
    return env->NewFloatArray(0);
  } catch (...) {
    LOGE("nativeEmbed: unknown exception");
    return env->NewFloatArray(0);
  }
}

/** The fixed length of every vector nativeEmbed returns for this handle — read from the model, never assumed by a caller. */
JNIEXPORT jint JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeEmbeddingDimension(JNIEnv *, jobject, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->model == nullptr) return 0;
    return llama_model_n_embd(session->model);
}

JNIEXPORT void JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return;
    if (session->mctx != nullptr) mtmd_free(session->mctx);
    if (session->ctx != nullptr) llama_free(session->ctx);
    if (session->model != nullptr) llama_model_free(session->model);
    delete session;
}

/**
 * Replaces the LoRA adapters on this session with [paths] at [scales]
 * (an empty array removes them all). Each file is a llama.cpp GGUF LoRA
 * (convert_lora_to_gguf.py) made for this same base model; a file that
 * does not match the model's tensors is refused by llama_adapter_lora_init.
 * The KV cache and the saved prefix state were computed with the old
 * weights, so both are dropped: the next turn decodes its prompt fresh.
 * Returns the number of adapters applied, or -(i + 1) when paths[i] could
 * not be loaded, or -1000 when the context refused the set (nothing
 * changes in either failure case).
 */
JNIEXPORT jint JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeSetLoraAdapters(
    JNIEnv *env, jobject, jlong handle, jobjectArray paths, jfloatArray scales) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->model == nullptr || session->ctx == nullptr) return -1000;
  try {
    const jsize n = env->GetArrayLength(paths);
    if (env->GetArrayLength(scales) != n) return -1000;
    std::vector<float> scaleValues((size_t) n);
    if (n > 0) env->GetFloatArrayRegion(scales, 0, n, scaleValues.data());
    std::vector<llama_adapter_lora *> loaded;
    for (jsize i = 0; i < n; i++) {
        auto *jpath = (jstring) env->GetObjectArrayElement(paths, i);
        const std::string path = toStdString(env, jpath);
        env->DeleteLocalRef(jpath);
        llama_adapter_lora *adapter = llama_adapter_lora_init(session->model, path.c_str());
        if (adapter == nullptr) {
            LOGE("failed to load LoRA adapter %s", path.c_str());
            for (auto *a : loaded) llama_adapter_lora_free(a);
            return -(i + 1);
        }
        loaded.push_back(adapter);
    }
    if (llama_set_adapters_lora(session->ctx, loaded.data(), loaded.size(), scaleValues.data()) != 0) {
        LOGE("llama_set_adapters_lora refused %d adapter(s)", (int) n);
        for (auto *a : loaded) llama_adapter_lora_free(a);
        return -1000;
    }
    for (auto *a : session->loras) llama_adapter_lora_free(a);
    session->loras = loaded;
    llama_memory_seq_rm(llama_get_memory(session->ctx), 0, -1, -1);
    session->cachedTokens.clear();
    session->prefixState.clear();
    session->prefixTokens.clear();
    LOGI("%d LoRA adapter(s) applied", (int) n);
    return n;
  } catch (const std::exception &e) {
    LOGE("nativeSetLoraAdapters: exception: %s", e.what());
    return -1000;
  } catch (...) {
    LOGE("nativeSetLoraAdapters: unknown exception");
    return -1000;
  }
}

JNIEXPORT void JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeCancel(JNIEnv *, jobject, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session != nullptr) session->cancelled.store(true);
}

JNIEXPORT jint JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeGenerate(
    JNIEnv *env, jobject, jlong handle, jstring systemPrompt, jstring userPrompt,
    jint maxTokens, jfloat temperature, jfloat topP, jint topK, jfloat repeatPenalty,
    jobject callback) {

    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return -1;
    session->cancelled.store(false);
    raiseThreadPriority();
  try {
    jclass callbackClass = env->GetObjectClass(callback);
    jmethodID onToken = env->GetMethodID(callbackClass, "onToken", "(Ljava/lang/String;)V");
    if (onToken == nullptr) return -2;

    const std::string prompt = applyChatTemplate(
        session, toStdString(env, systemPrompt), toStdString(env, userPrompt));

    std::vector<llama_token> tokens(prompt.size() + 64);
    int32_t count = llama_tokenize(
        session->vocab, prompt.c_str(), (int32_t) prompt.size(),
        tokens.data(), (int32_t) tokens.size(), true, true);
    if (count < 0) {
        tokens.resize(-count);
        count = llama_tokenize(
            session->vocab, prompt.c_str(), (int32_t) prompt.size(),
            tokens.data(), (int32_t) tokens.size(), true, true);
    }
    if (count <= 0) return -3;
    tokens.resize(count);

    const uint32_t contextSize = llama_n_ctx(session->ctx);
    // The context engine above this layer estimates tokens with a heuristic,
    // not this model's real tokenizer — for Cyrillic text especially, that
    // estimate can undercount enough that an assembled prompt looks like it
    // fits and then does not. Failing outright here turned that estimation
    // gap into "the model doesn't respond, no explanation" for exactly the
    // conversations most likely to be long: many turns, attached documents,
    // recalled memory. Truncating to the most recent tokens — the ones most
    // likely to matter for the answer — keeps the turn alive instead.
    const uint32_t reserved = std::min<uint32_t>((uint32_t) std::max(maxTokens, 0), contextSize / 4);
    if ((uint32_t) count + reserved >= contextSize) {
        const int32_t keep = (int32_t) contextSize - (int32_t) reserved - 1;
        if (keep <= 0) return -4; // context too small to hold any prompt at all
        const int32_t drop = count - keep;
        if (drop > 0) {
            tokens.erase(tokens.begin(), tokens.begin() + drop);
            LOGI("prompt of %d tokens truncated to %d to fit context of %u",
                 count, keep, contextSize);
            count = keep;
        }
    }

    // The Kotlin side resends the whole conversation as prompt text every
    // turn rather than an incremental continuation, but for a plain
    // back-and-forth chat that resent text is just the previous prompt with
    // new content appended — the shared prefix's KV state is still exactly
    // what it was. Trimming the cache to the longest common prefix (instead
    // of clearing it outright) and decoding only the diverged suffix reuses
    // that state; llama_batch_get_one's automatic position tracking then
    // continues correctly from the trim point on its own. When nothing
    // matches (commonPrefixLen == 0) this is equivalent to the old
    // unconditional clear; when the whole prompt already matches, it is a
    // no-op. A prompt that reorders earlier content (attachments, recalled
    // memory) simply gets a short or zero common prefix and falls back to
    // redecoding it — never wrong, just not sped up.
    size_t commonPrefixLen = 0;
    const size_t maxCommon = std::min(session->cachedTokens.size(), (size_t) count);
    while (commonPrefixLen < maxCommon && session->cachedTokens[commonPrefixLen] == tokens[commonPrefixLen]) {
        commonPrefixLen++;
    }
    // The return value matters: recurrent and hybrid memory (Mamba, RWKV,
    // LFM2, Qwen3.5's linear-attention layers) can only roll back the last
    // few tokens; asked to drop more, llama_memory_seq_rm returns false and
    // removes nothing. Ignored, the previous turn's whole state stayed in
    // place under the new prompt -- a device test of LFM2.5 answered "Paris"
    // to "What is 7 + 5?" right after being asked about France. Clearing
    // everything and decoding the whole prompt is always correct.
    session->stateReset = false;
    // > 0: once the prefill has decoded this many tokens, copy the state (see Session::prefixState).
    size_t snapshotAt = 0;
    size_t shared = 0;
    if (!llama_memory_seq_rm(llama_get_memory(session->ctx), 0, (llama_pos) commonPrefixLen, -1)) {
        llama_memory_seq_rm(llama_get_memory(session->ctx), 0, -1, -1);
        session->stateReset = true;
        shared = commonPrefixLen;
        commonPrefixLen = 0;
    }
    // Starting from nothing on a model that cannot trim (also the first prompt after a load).
    if (commonPrefixLen == 0 &&
        (session->stateReset || llama_model_is_recurrent(session->model) || llama_model_is_hybrid(session->model))) {
        // A saved prefix this prompt starts with: restore it, decode only the rest.
        const size_t saved = session->prefixTokens.size();
        const bool usable = saved > 0 && saved < (size_t) count &&
            std::equal(session->prefixTokens.begin(), session->prefixTokens.end(), tokens.begin());
        if (usable && llama_state_seq_set_data(session->ctx, session->prefixState.data(), session->prefixState.size(), 0) > 0) {
            commonPrefixLen = saved;
        } else {
            // A failed restore can leave part of the copy behind: start from nothing again.
            if (usable) llama_memory_seq_rm(llama_get_memory(session->ctx), 0, -1, -1);
            // What this prompt shares with the last one is what the next one will likely share too.
            if (shared >= MIN_PREFIX_SNAPSHOT_TOKENS && shared < (size_t) count) {
                snapshotAt = shared;
            } else {
                // Nothing shared yet (the first prompt after a load): the end of the
                // first turn -- normally the system prompt -- is the likely shared part.
                for (int32_t i = 1; i + 1 < count; i++) {
                    if (llama_vocab_is_control(session->vocab, tokens[i])) {
                        if ((size_t) (i + 1) >= MIN_PREFIX_SNAPSHOT_TOKENS) snapshotAt = (size_t) (i + 1);
                        break;
                    }
                }
            }
        }
    }

    // Processed in BATCH_SIZE-token pieces, checking cancellation between
    // them — a single llama_decode() call over the whole prompt cannot be
    // interrupted mid-call, so a long prompt (a full conversation resent
    // every turn, easily thousands of tokens) previously meant a cancel
    // request from Kotlin did nothing until that entire call returned,
    // however long that took. That left this thread still inside
    // llama_decode() well after the Kotlin side had given up and moved on;
    // if the model was then evicted to make room for a different one, its
    // context was freed while this call was still using it — a
    // use-after-free, and a very plausible cause of a crash that only shows
    // up after a timeout or a model switch, not on a plain single turn.
    // Measured, not guessed at. "First token after 141 seconds" says nothing
    // about whether that was a large prompt processed at a normal rate, a
    // small one processed at a collapsed rate, or prefix reuse silently not
    // working — and those want completely different fixes. Recorded per turn
    // and reported through nativeLastTurnStats.
    const int64_t prefillStart = nowMs();
    session->promptTokens = count;
    session->reusedTokens = (int32_t) commonPrefixLen;
    for (int32_t offset = (int32_t) commonPrefixLen; offset < count;) {
        if (session->cancelled.load()) {
            // Only the prefix through `offset` actually made it into the KV
            // cache — trusting the full intended prompt here would make the
            // next call's common-prefix comparison believe tokens are cached
            // that never got decoded.
            session->cachedTokens.assign(tokens.begin(), tokens.begin() + offset);
            session->prefillMs = nowMs() - prefillStart;
            return 0;
        }
        int32_t batchCount = std::min(BATCH_SIZE, count - offset);
        // Stop the batch exactly at the snapshot point, so the copy holds that prefix and nothing more.
        if (snapshotAt > (size_t) offset && snapshotAt < (size_t) (offset + batchCount)) {
            batchCount = (int32_t) snapshotAt - offset;
        }
        if (llama_decode(session->ctx, llama_batch_get_one(tokens.data() + offset, batchCount)) != 0) {
            // Cache state after a failed decode is unknown; force a full
            // redecode on the next call rather than risk trusting it.
            session->cachedTokens.clear();
            session->prefillMs = nowMs() - prefillStart;
            return -5;
        }
        offset += batchCount;
        if (snapshotAt > 0 && (size_t) offset == snapshotAt) {
            const size_t size = llama_state_seq_get_size(session->ctx, 0);
            session->prefixState.resize(size);
            if (size > 0 && llama_state_seq_get_data(session->ctx, session->prefixState.data(), size, 0) == size) {
                session->prefixTokens.assign(tokens.begin(), tokens.begin() + offset);
                LOGI("saved the state after a %d-token prefix (%zu bytes)", offset, size);
            } else {
                session->prefixState.clear();
                session->prefixTokens.clear();
            }
        }
    }
    session->prefillMs = nowMs() - prefillStart;

    const int64_t decodeStart = nowMs();
    DecodeLoopResult result = runDecodeLoop(
        env, session, callback, onToken, maxTokens, temperature, topP, topK, repeatPenalty,
        (uint32_t) count, contextSize);
    session->decodeMs = nowMs() - decodeStart;
    session->decodedTokens = result.produced;
    // Whatever prompt tokens were decoded plus whichever generated tokens
    // were themselves decoded back in are what the KV cache actually holds
    // now, regardless of which of the above paths (EOG, maxTokens, cancelled)
    // stopped the loop.
    session->cachedTokens.assign(tokens.begin(), tokens.begin() + count);
    session->cachedTokens.insert(session->cachedTokens.end(), result.generatedTokens.begin(), result.generatedTokens.end());
    return result.produced;
  } catch (const std::exception &e) {
    // Same reasoning as nativeLoad's catch: a thrown std::bad_alloc (a large
    // prompt's token/KV-cache allocations are the likeliest source, under
    // memory pressure) must not cross the JNI boundary uncaught — that
    // aborts the whole process with std::terminate() rather than surfacing
    // as a turn Kotlin can show an error for and let the user retry.
    LOGE("nativeGenerate: exception: %s", e.what());
    return -10;
  } catch (...) {
    LOGE("nativeGenerate: unknown exception");
    return -10;
  }
}

/**
 * True for an encoder-decoder GGUF (T5-family — MADLAD-400 is the one this
 * app knows about, see TranslationModels.kt) loaded through [nativeLoad],
 * false for every ordinary decoder-only chat GGUF. [LlamaCppRuntime] reads
 * this once after loading to decide whether a turn goes through
 * [nativeGenerate]'s chat-template path or [nativeGenerateT5]'s — feeding a
 * decoder-only model's prompt straight to [nativeGenerateT5] would call
 * llama_encode() on a model that has no encoder at all (undefined behaviour
 * upstream); the reverse would run T5 through a chat template it was never
 * trained on and produce nonsense, not an error. Cheap: reads a field
 * already resolved at load time, no extra work over what nativeLoad did.
 */
JNIEXPORT jboolean JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeHasEncoder(JNIEnv *, jobject, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->model == nullptr) return JNI_FALSE;
    return llama_model_has_encoder(session->model) ? JNI_TRUE : JNI_FALSE;
}

/**
 * Generation for an encoder-decoder (T5-family) model — MADLAD-400's own
 * expected input, `<2xx> source text` with `xx` the target language code
 * (built in Kotlin; see TranslationActivity), fed to the encoder whole, then
 * the decoder sampled token by token the same way [nativeGenerate]'s chat
 * path already does.
 *
 * Deliberately not folded into [nativeGenerate]: that function's prompt
 * comes from [applyChatTemplate] (a chat turn) and reuses a cross-call KV
 * prefix cache ([Session::cachedTokens]) tuned for a resent multi-turn
 * conversation. Neither applies here — there is no chat template for T5, and
 * a one-shot translation call has no meaningful prefix to reuse — so this is
 * its own function with its own, much shorter, one-shot path: tokenize,
 * [llama_encode] once, prime the decoder with its start token, then hand off
 * to the exact same [runDecodeLoop] the chat path uses for everything after
 * that first token. `llama_memory_seq_rm(..., -1, -1)` up front clears
 * whatever a *previous* call on this same session left behind — encoder
 * output and decoder KV state both — since unlike chat turns, one
 * translation request has nothing worth carrying into the next.
 */
JNIEXPORT jint JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeGenerateT5(
    JNIEnv *env, jobject, jlong handle, jstring sourceText,
    jint maxTokens, jfloat temperature, jfloat topP, jint topK, jfloat repeatPenalty,
    jobject callback) {

    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return -1;
    session->cancelled.store(false);
    raiseThreadPriority();
  try {
    jclass callbackClass = env->GetObjectClass(callback);
    jmethodID onToken = env->GetMethodID(callbackClass, "onToken", "(Ljava/lang/String;)V");
    if (onToken == nullptr) return -2;

    const std::string source = toStdString(env, sourceText);

    std::vector<llama_token> tokens(source.size() + 64);
    int32_t count = llama_tokenize(
        session->vocab, source.c_str(), (int32_t) source.size(),
        tokens.data(), (int32_t) tokens.size(), true, true);
    if (count < 0) {
        tokens.resize(-count);
        count = llama_tokenize(
            session->vocab, source.c_str(), (int32_t) source.size(),
            tokens.data(), (int32_t) tokens.size(), true, true);
    }
    if (count <= 0) return -3;
    tokens.resize(count);

    const uint32_t contextSize = llama_n_ctx(session->ctx);
    const uint32_t reserved = std::min<uint32_t>((uint32_t) std::max(maxTokens, 0) + 4, contextSize / 2);
    if ((uint32_t) count + reserved >= contextSize) {
        count = (int32_t) contextSize - (int32_t) reserved - 1;
        if (count <= 0) return -4; // context too small to hold any source text at all
    }

    // ggml's ARM-optimized Q4_K repack GEMM kernel (ggml_gemm_q4_K_8x8_q8_K,
    // used for MADLAD-400's quantization on a REPACK-capable CPU — see the
    // feature line this app logs at startup) crashes (SIGILL/ILL_ILLOPC —
    // not a plain segfault) on the tiny row counts this function is
    // normally called with. MADLAD-400's own `<2xx> text` format tokenizes a
    // short phrase down to a handful of tokens, and two earlier, narrower
    // paddings (a plain multiple of 4 — the row-count assert in this
    // kernel's portable *_generic fallback, ggml_gemm_q4_K_8x8_q8_K_generic,
    // which is not the function actually crashing — and, separately, one
    // thread doing the whole batch instead of several dividing it) each
    // still crashed on a real device afterward. Neither repack.cpp nor
    // repack.h in ggml's own source at this pinned tag even contains the
    // optimized kernel's actual chunking logic (tensor_traits::
    // forward_mul_mat_one_chunk isn't in either file), so its real alignment
    // requirement is not something this app can pin down from outside it.
    // 32 is a wide margin past the "8x8" tile size the type name itself
    // advertises, at negligible extra cost — a T5 encoder pass this short is
    // already the fast part of a translation. Padding the encoder batch is
    // a call-site workaround either way, not a change to ggml itself. EOS is
    // what padding already means at the *end* of this exact input —
    // llama_tokenize above was called with add_special=true, so the real
    // content already ends on one; extending that boundary marker perturbs
    // self-attention far less than any other filler token would.
    const int32_t paddedCount = ((count + 31) / 32) * 32;
    if (paddedCount > count) {
        const llama_token padToken = llama_vocab_eos(session->vocab);
        if ((size_t) paddedCount > tokens.size()) tokens.resize(paddedCount);
        for (int32_t i = count; i < paddedCount; i++) tokens[i] = padToken;
    }

    // No prefix to reuse across calls — see this function's own doc comment.
    llama_memory_seq_rm(llama_get_memory(session->ctx), 0, -1, -1);

    llama_batch encoderBatch = llama_batch_init(paddedCount, 0, 1);
    for (int32_t i = 0; i < paddedCount; i++) {
        encoderBatch.token[i] = tokens[i];
        encoderBatch.pos[i] = i;
        encoderBatch.n_seq_id[i] = 1;
        encoderBatch.seq_id[i][0] = 0;
        encoderBatch.logits[i] = false; // the encoder's own output isn't sampled
    }
    encoderBatch.n_tokens = paddedCount;
    // Padding the *total* token count to a multiple of 4 (above) was not
    // enough on its own — a real device crash trace showed the identical
    // SIGILL in ggml_gemm_q4_K_8x8_q8_K again after that fix, in what were
    // two different worker threads at once. ggml's CPU backend splits a
    // multi-token batch's matmul work across session->threads worker
    // threads (see forward_mul_mat_one_chunk — one chunk per thread), so
    // that kernel's row-count assert is checked against each thread's own
    // *chunk*, not the padded total; four threads dividing even a
    // conveniently-sized batch can still each land on a chunk that isn't
    // itself a multiple of 4. A handful of tokens gains nothing from
    // parallelizing across threads anyway, so sidestepping the chunking
    // entirely — one thread, one chunk, always exactly this function's own
    // already-padded total — is more reliable than trying to predict
    // ggml's own chunk-size arithmetic from outside it. n_threads_batch is
    // what controls this (per llama.h: "used for prompt and batch
    // processing"); restored right after, since this only needs to hold for
    // the encoder call itself.
    llama_set_n_threads(session->ctx, session->threads, 1);
    const int32_t encodeResult = llama_encode(session->ctx, encoderBatch);
    llama_set_n_threads(session->ctx, session->threads, session->threads);
    llama_batch_free(encoderBatch);
    if (encodeResult != 0) {
        LOGE("nativeGenerateT5: encode failed (%d)", encodeResult);
        return -5;
    }

    llama_token decoderStart = llama_model_decoder_start_token(session->model);
    if (decoderStart < 0) decoderStart = llama_vocab_bos(session->vocab);
    if (llama_decode(session->ctx, llama_batch_get_one(&decoderStart, 1)) != 0) {
        LOGE("nativeGenerateT5: decoder priming failed");
        return -6;
    }

    DecodeLoopResult result = runDecodeLoop(
        env, session, callback, onToken, maxTokens, temperature, topP, topK, repeatPenalty,
        /*used=*/1, contextSize);
    // Not tracked in Session::cachedTokens/promptTokens — those belong to
    // nativeGenerate's chat-turn cache, which this one-shot path doesn't
    // participate in.
    session->decodedTokens = result.produced;
    return result.produced;
  } catch (const std::exception &e) {
    LOGE("nativeGenerateT5: exception: %s", e.what());
    return -10;
  } catch (...) {
    LOGE("nativeGenerateT5: unknown exception");
    return -10;
  }
}

/**
 * Loads the projector companion file a vision-capable model ships alongside
 * its main GGUF — llama.cpp keeps the vision encoder in a separate file
 * (mmproj), not baked into the model weights, so this is a second call after
 * nativeLoad, not part of it. Safe to skip: a model with no projector on
 * disk simply never gets this called, and behaves exactly as it always did.
 */
JNIEXPORT jboolean JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeLoadMmproj(
    JNIEnv *env, jobject, jlong handle, jstring mmprojPath, jint threads) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->model == nullptr) return JNI_FALSE;
    if (session->mctx != nullptr) return JNI_TRUE; // already loaded for this session
  try {
    const std::string path = toStdString(env, mmprojPath);
    // mtmd logs through its own logger: route it like llama.cpp's, so its errors reach the app log too.
    mtmd_log_set(logCallback, nullptr);
    mtmd_context_params params = mtmd_context_params_default();
    // Matches nativeLoad's n_gpu_layers = 0: this build is CPU-only, no
    // per-vendor Android GPU backend to offload the vision encoder to either.
    params.use_gpu = false;
    params.n_threads = threads;

    mtmd_context *mctx = mtmd_init_from_file(path.c_str(), session->model, params);
    if (mctx == nullptr) {
        LOGE("failed to load mmproj from %s", path.c_str());
        return JNI_FALSE;
    }
    if (!mtmd_support_vision(mctx)) {
        // A real file that loaded cleanly but isn't actually an image
        // projector for this model — wrong file, not a broken one. Reported
        // as a load failure either way: there is nothing useful to do with
        // an mctx that cannot encode images.
        LOGE("mmproj %s loaded but reports no vision support", path.c_str());
        mtmd_free(mctx);
        return JNI_FALSE;
    }
    session->mctx = mctx;
    LOGI("mmproj loaded from %s", path.c_str());
    return JNI_TRUE;
  } catch (const std::exception &e) {
    LOGE("nativeLoadMmproj: exception: %s", e.what());
    return JNI_FALSE;
  } catch (...) {
    LOGE("nativeLoadMmproj: unknown exception");
    return JNI_FALSE;
  }
}

/**
 * Same shape as nativeGenerate, for a turn with one or more attached images,
 * shown to the model in the order given.
 * Deliberately a separate entry point rather than an optional-image branch
 * inside nativeGenerate: the prompt-caching machinery there (commonPrefixLen
 * against session->cachedTokens) operates on a plain llama_token vector,
 * which an image chunk's embeddings are not representable as — mixing the
 * two would mean either corrupting that cache or silently disabling it for
 * every text-only turn too. This path always starts the KV cache clean.
 *
 * Takes the raw image bytes, not file paths: the Kotlin side already holds
 * an attached image as a decoded byte array (ImageRef carries a `data:`
 * URI, built that way so the cloud vision path — core/openai, plain JVM,
 * no Android Context — never needs to resolve a content:// URI itself).
 * Reusing that same representation here avoids a second, file-based
 * encoding existing solely for this path.
 */
JNIEXPORT jint JNICALL
Java_ai_localstudio_app_llama_LlamaBridge_nativeGenerateWithImages(
    JNIEnv *env, jobject, jlong handle, jstring systemPrompt, jstring userPrompt, jobjectArray images,
    jint maxTokens, jfloat temperature, jfloat topP, jint topK, jfloat repeatPenalty,
    jobject callback) {

    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return -1;
    if (session->mctx == nullptr) return -6; // no projector loaded for this model
    session->cancelled.store(false);
    raiseThreadPriority();
    // What llama.cpp/mtmd log as errors during this turn is what nativeLastLoadError reports if it fails.
    setLastError("");
  try {
    jclass callbackClass = env->GetObjectClass(callback);
    jmethodID onToken = env->GetMethodID(callbackClass, "onToken", "(Ljava/lang/String;)V");
    if (onToken == nullptr) return -2;

    const jsize imageCount = images == nullptr ? 0 : env->GetArrayLength(images);
    if (imageCount <= 0) return -7;
    std::vector<mtmd::bitmap_ptr> bitmapsOwned;
    std::string markers;
    for (jsize i = 0; i < imageCount; i++) {
        auto imageBytes = (jbyteArray) env->GetObjectArrayElement(images, i);
        if (imageBytes == nullptr) return -7;
        const jsize imageLen = env->GetArrayLength(imageBytes);
        jbyte *imageData = env->GetByteArrayElements(imageBytes, nullptr);
        if (imageData == nullptr) {
            // The JNI spec allows this to fail and return null rather than
            // guarantee a buffer — realistically only under exactly the memory
            // pressure this app already runs close to. Passing null straight
            // into mtmd_helper_bitmap_init_from_buf would be a null-pointer
            // dereference a few frames down, not a clean failure.
            LOGE("GetByteArrayElements returned null for attached image %d (%d bytes)", (int) i, (int) imageLen);
            env->DeleteLocalRef(imageBytes);
            return -7;
        }
        mtmd_helper_bitmap_wrapper wrapper = mtmd_helper_bitmap_init_from_buf(
            session->mctx, reinterpret_cast<const unsigned char *>(imageData), (size_t) imageLen, false);
        env->ReleaseByteArrayElements(imageBytes, imageData, JNI_ABORT); // read-only access, nothing to write back
        env->DeleteLocalRef(imageBytes);
        if (wrapper.bitmap == nullptr) {
            LOGE("could not decode attached image %d (%d bytes)", (int) i, (int) imageLen);
            return -7;
        }
        if (wrapper.video_ctx != nullptr) mtmd_helper_video_free(wrapper.video_ctx); // not used for a still image
        bitmapsOwned.emplace_back(wrapper.bitmap);
        markers += std::string(mtmd_default_marker()) + "\n";
    }

    // Each marker is where mtmd_tokenize puts one image's chunk between text
    // chunks — all placed before the question, in order, so the model reads
    // the images, then what it was asked about them, matching
    // how the same request would read for a vision-capable cloud model.
    const std::string userWithMarker = markers + toStdString(env, userPrompt);
    const std::string prompt = applyChatTemplate(session, toStdString(env, systemPrompt), userWithMarker);

    mtmd_input_text text{prompt.c_str(), prompt.size(), true, true};
    mtmd::input_chunks chunks(mtmd_input_chunks_init());
    std::vector<const mtmd_bitmap *> bitmaps;
    for (const auto &owned : bitmapsOwned) bitmaps.push_back(owned.get());
    const int32_t tokenizeResult = mtmd_tokenize(session->mctx, chunks.ptr.get(), &text, bitmaps.data(), bitmaps.size());
    if (tokenizeResult != 0) {
        LOGE("mtmd_tokenize failed with code %d", tokenizeResult);
        return -8;
    }

    // No prefix reuse — see this function's own doc comment. Also clears
    // session->cachedTokens so a *later* plain-text turn does not try to
    // match a prefix against tokens this turn never actually decoded via
    // the plain path.
    llama_memory_seq_rm(llama_get_memory(session->ctx), 0, 0, -1);
    session->cachedTokens.clear();

    const int64_t prefillStart = nowMs();
    session->promptTokens = (int32_t) mtmd_helper_get_n_tokens(chunks.ptr.get());
    session->reusedTokens = 0;

    // mtmd_helper_eval_chunks() runs every chunk — including the image
    // encode itself, a single monolithic ggml graph compute with no
    // checkpoint inside it — as one call with no way to interrupt it.
    // Measured on a real device: an unquantized (F16) vision encoder
    // running on CPU turned one image turn's encode phase into 44
    // minutes, and nativeCancel() (and the 5-minute timeout above it on
    // the Kotlin side) had no effect whatsoever, because session->cancelled
    // was never even looked at until that single call finally returned.
    // Evaluating one chunk at a time via mtmd_helper_eval_chunk_single()
    // instead — the documented equivalent, per chunk — adds a checkpoint
    // between chunks (typically text, image, text: 2-3 total) where a
    // cancel or timeout actually takes hold, rather than nowhere at all.
    // It cannot interrupt a single chunk's own compute — nothing this app
    // calls into can — but it bounds the uncancellable window to one
    // chunk's cost instead of the whole turn's.
    llama_pos nPast = 0;
    int32_t evalResult = 0;
    const size_t chunkCount = mtmd_input_chunks_size(chunks.ptr.get());
    for (size_t i = 0; i < chunkCount; i++) {
        if (session->cancelled.load()) {
            session->prefillMs = nowMs() - prefillStart;
            return 0;
        }
        const mtmd_input_chunk *chunk = mtmd_input_chunks_get(chunks.ptr.get(), i);
        // In, not just out: for a text chunk the helper ADDS that chunk's tokens to
        // *new_n_past (only an image chunk sets it). Starting it at 0 made every text
        // chunk reset the position to its own length -- harmless with one image (the
        // decode loop that follows takes positions from the KV cache), fatal with two:
        // the "\n" between the images put the second image back at position 1, over
        // cells already in use, and llama_decode refused it (-9, #479, two models).
        llama_pos chunkNPast = nPast;
        evalResult = mtmd_helper_eval_chunk_single(
            session->mctx, session->ctx, chunk, nPast, /*seq_id=*/0,
            BATCH_SIZE, /*logits_last=*/(i + 1 == chunkCount), &chunkNPast);
        if (evalResult != 0) {
            LOGE("chunk %zu of %zu (%s, %zu tokens) failed at position %d: %d", i + 1, chunkCount,
                 mtmd_input_chunk_get_type(chunk) == MTMD_INPUT_CHUNK_TYPE_TEXT ? "text" : "image",
                 mtmd_input_chunk_get_n_tokens(chunk), (int) nPast, evalResult);
            char where[160];
            snprintf(where, sizeof(where), "chunk %zu of %zu (%s, %zu tokens) at position %d: %d", i + 1, chunkCount,
                     mtmd_input_chunk_get_type(chunk) == MTMD_INPUT_CHUNK_TYPE_TEXT ? "text" : "image",
                     mtmd_input_chunk_get_n_tokens(chunk), (int) nPast, evalResult);
            appendLastError(where);
            break;
        }
        nPast = chunkNPast;
    }
    session->prefillMs = nowMs() - prefillStart;
    if (evalResult != 0) {
        LOGE("mtmd_helper_eval_chunk_single failed with code %d", evalResult);
        return -9;
    }
    const llama_pos newNPast = nPast;

    const uint32_t contextSize = llama_n_ctx(session->ctx);
    const int64_t decodeStart = nowMs();
    DecodeLoopResult result = runDecodeLoop(
        env, session, callback, onToken, maxTokens, temperature, topP, topK, repeatPenalty,
        (uint32_t) newNPast, contextSize);
    session->decodeMs = nowMs() - decodeStart;
    session->decodedTokens = result.produced;
    // cachedTokens stays empty: an image turn's prompt tokens are chunk
    // embeddings, not the plain llama_token vector prefix reuse compares
    // against, so there is nothing valid to record as a reusable prefix —
    // the next turn (image or plain text) redecodes from scratch either way.
    return result.produced;
  } catch (const std::exception &e) {
    // Same reasoning as nativeGenerate's catch — an unquantized vision
    // encoder pass is one of the larger single allocations this app makes,
    // exactly where a std::bad_alloc is most likely to actually be thrown
    // rather than the process just being killed outright.
    LOGE("nativeGenerateWithImages: exception: %s", e.what());
    return -10;
  } catch (...) {
    LOGE("nativeGenerateWithImages: unknown exception");
    return -10;
  }
}

} // extern "C"
