package ai.localstudio.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import ai.localstudio.app.attach.DocumentIngest
import ai.localstudio.app.databinding.ActivityChatBinding
import ai.localstudio.app.history.ChatHistoryStore
import ai.localstudio.app.history.Conversation
import ai.localstudio.app.history.toMessage
import ai.localstudio.app.history.toStored
import ai.localstudio.app.llama.GenerationKeepAliveService
import ai.localstudio.app.whisper.AudioRecorder
import ai.localstudio.app.whisper.WhisperModels
import ai.localstudio.core.engine.UserRequest
import ai.localstudio.core.runtime.ANSWERED_BY_LABEL
import ai.localstudio.core.runtime.OperationTimeoutException
import ai.localstudio.core.runtime.withOperationTimeout
import ai.localstudio.core.model.ImageRef
import ai.localstudio.core.pipeline.ConversationTurn
import ai.localstudio.core.pipeline.NodeValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class ChatActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChatBinding
    private lateinit var container: AppContainer
    private lateinit var history: ChatHistoryStore
    private val adapter = MessageAdapter()
    private var conversationId = "chat-" + System.currentTimeMillis()
    private val recorder = AudioRecorder()
    private var isGenerating = false
    private var generationJob: kotlinx.coroutines.Job? = null
    // Set for the duration of finalizeRecording()'s async transcribe() call —
    // both a guard against pressing Send while it's running (see send()) and
    // part of why the mic button alone isn't enough to tell "busy" from
    // "idle" for that check.
    private var isTranscribing = false
    // Computed once when a recording starts (see toggleRecording()) and
    // reused by both the preview loop and the final pass — see
    // detectSpokenLanguage()'s own comment for why this is read from the
    // conversation rather than the device's system language.
    private var micLanguageHint = "auto"
    // Distinguishes "user tapped stop" from every other way generate() can
    // fail, so cancelling shows a plain "stopped" line instead of an error.
    private var stoppedByUser = false
    private var previewJob: kotlinx.coroutines.Job? = null
    // Whatever was already typed before the mic was tapped — live preview
    // updates the field repeatedly while recording, and each update must
    // still be "the old text plus what's been said so far", not overwrite it.
    private var recordingPrefix = ""

    // Staged for exactly one turn, then cleared — an attached image is a
    // question about *this* photo, not something to keep resending on every
    // later message the way a document's extracted text is kept in memory.
    private var pendingImage: ImageRef? = null

    /**
     * Documents attached during *this* open chat, not [AppContainer]'s whole
     * shared library (container.documents.list(), which is genuinely global
     * across every chat — see FilesActivity's own doc comment). That
     * distinction used to not matter: attachedDocuments only ever produced a
     * one-line "user attached these files" mention. It started mattering the
     * moment a document's actual extracted content began being force-fetched
     * every turn (see NodeExecutors.contextBuild) — the global list would
     * have force-fed an unrelated PDF from a *different* chat, attached
     * hours or days earlier, into every unrelated turn of this one, and did
     * exactly that on a real device before this existed: asked about an
     * attached photo, the local model brought up "no information in the
     * provided PDF" — a file this conversation never even attached.
     */
    private val sessionDocumentNames = mutableListOf<String>()

    private val pickDocument = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            val mimeType = contentResolver.getType(it).orEmpty()
            if (mimeType.startsWith("image/")) attachImage(it) else ingestDocument(it)
        }
    }

    /**
     * The history screen only reports what happened; loading and clearing
     * stay here, where the conversation actually lives.
     */
    private val openHistory = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data ?: return@registerForActivityResult
        data.getStringExtra(HistoryActivity.EXTRA_CONVERSATION_ID)?.let { id ->
            history.load(id)?.let { openConversation(it) }
        }
        // A chat can be deleted while it is the one on screen. Left alone,
        // the next message would recreate the file that was just deleted.
        data.getStringExtra(HistoryActivity.EXTRA_DELETED_ID)?.let { deleted ->
            if (deleted == conversationId) startNewConversation()
        }
    }

    private val requestMicPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) toggleRecording() else Toast.makeText(this, R.string.chat_mic_permission, Toast.LENGTH_SHORT).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        container = AppContainer.get(this)
        history = ChatHistoryStore(this)
        // Weekly model discovery on start (Wi-Fi only), and its findings -- or a finished test -- shown as soon as they are in.
        if (container.startWeeklyDiscoveryIfDue()) ai.localstudio.app.models.ModelDownloadService.ensureStarted(this)
        DiscoveryNotice.watch(this)
        binding.root.applySystemBarInsets(applyImeInset = true)

        binding.messages.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.messages.adapter = adapter
        // RecyclerView's default ItemAnimator cross-fades a changed item —
        // old view faded out, new view faded in — on every notifyItemChanged.
        // For a bubble growing in place several times a second while
        // streaming, that fade reads as the whole answer flickering/jittering
        // instead of text smoothly appearing, which is the one thing this
        // update is actually supposed to look like.
        (binding.messages.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
            ?.supportsChangeAnimations = false

        binding.sendButton.setOnClickListener { if (isGenerating) stopGeneration() else send() }
        // Back during an answer leaves the app but keeps this screen, so the answer goes on
        // (Roman: a two-minute answer stopped when he left the chat). The screen is kept
        // only while answering: otherwise Back closes it as usual.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isGenerating) {
                    moveTaskToBack(true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
        binding.attachButton.setOnClickListener { pickDocument.launch("*/*") }
        binding.pendingImageClear.setOnClickListener { clearPendingImage() }
        binding.micButton.setOnClickListener { onMicClicked() }

        // The app being killed in the background is routine on Android, not
        // exceptional — resuming the most recent conversation instead of a
        // blank screen is what makes that invisible to the user.
        history.list().firstOrNull()?.let { latest ->
            conversationId = latest.id
            latest.messages.forEach { adapter.add(it.toMessage()) }

            // A conversation whose last saved message is the user's own,
            // with nothing after it, means that turn's generation never
            // finished being persisted — most likely the process died
            // mid-turn (a native crash in llama.cpp cannot be caught the way
            // a Kotlin exception can, so no error bubble was ever shown), or
            // the app was reclaimed by Android while a reply was still being
            // generated. Either way, silence here used to read as "my
            // message vanished" — this turns it into a visible, explained
            // one instead, and only fires once: persisting it below means
            // the next launch sees a non-"Вы" last message and stays quiet.
            val lastMessage = adapter.messages().lastOrNull()
            if (lastMessage != null && lastMessage.role == Message.ROLE_USER) {
                container.appLog.record(
                    "INTERRUPTED_TURN",
                    "Conversation $conversationId: last message has no reply after relaunch",
                )
                adapter.add(Message.error(body = getString(R.string.chat_interrupted), details = null))
                persist()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        container.whisperEngine.release()
        container.whisperPreviewEngine.release()
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        warmTravelModel()
    }

    /** With TravelModel as the chat's model, loads it while the user types (seconds off the first answer). */
    private fun warmTravelModel() {
        if (isGenerating) return
        lifecycleScope.launch(Dispatchers.IO) {
            val data = runCatching { ai.localstudio.app.travel.TravelGuideAnswerer.loadData(this@ChatActivity) }.getOrNull() ?: return@launch
            if (!container.chatUsesTravelModel(data.modelRepo)) return@launch
            container.warmTravelGuide(data.modelRepo, data.systemPrompt)?.takeIf { it > 0 }?.let {
                container.appLog.record("TRAVEL_CHAT", "model loaded ahead of the question in $it ms")
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // Chat-specific first — these act on *this conversation's* content,
        // unlike everything UtilityMenu adds below.
        menu.add(0, MENU_MEMORY, 0, memoryTitle()).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, MENU_HISTORY, 0, R.string.menu_history)
        menu.add(0, MENU_FILES, 0, R.string.menu_files)
        menu.add(0, MENU_SHARE_CHAT, 0, R.string.menu_share_chat)
        menu.add(0, MENU_CLEAR, 0, R.string.menu_clear)
        // The same shared entries every other utility screen offers, in the
        // same order, Log last — kept in exactly one place (UtilityMenu) so
        // this menu can no longer drift out of sync with theirs. It used to:
        // Log sat right after Share/Clear here, well before Transcribe/
        // Benchmark/Translation/Phrasebook, because each of those got added
        // by hand in this file independently of UtilityMenu's own list.
        // History is skipped here specifically — see UtilityMenu.inflate's
        // own doc comment on why this screen keeps its own.
        UtilityMenu.inflate(this, menu, skip = setOf(HistoryActivity::class.java))
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(MENU_MEMORY)?.setTitle(memoryTitle())
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        MENU_MEMORY -> {
            startActivity(Intent(this, MemoryActivity::class.java))
            true
        }

        MENU_CLEAR -> {
            startNewConversation()
            true
        }

        MENU_SHARE_CHAT -> {
            shareChat()
            true
        }

        // Kept local rather than routed through UtilityMenu.handle(): that
        // does a plain startActivity, and showHistory() needs the result
        // HistoryActivity sends back (which conversation got picked, or
        // deleted) to actually act on it — see openHistory's own doc
        // comment. Skipped from UtilityMenu.inflate() above for exactly
        // this reason.
        MENU_HISTORY -> {
            showHistory()
            true
        }

        // A conversation's own attached files — see FilesActivity's own doc
        // comment on why this lives only here, not in UtilityMenu's shared
        // list: every other screen offering it read as a general file
        // manager it isn't. Same CLEAR_TOP/SINGLE_TOP navigation as
        // UtilityMenu.handle, for the same reason (see its own doc comment).
        MENU_FILES -> {
            startActivity(
                Intent(this, FilesActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
            )
            true
        }

        else -> UtilityMenu.handle(this, item.itemId) || super.onOptionsItemSelected(item)
    }

    /** Shares the whole visible conversation as plain text — one message per paragraph, in order. */
    private fun shareChat() {
        val messages = adapter.messages()
        if (messages.isEmpty()) {
            Toast.makeText(this, R.string.chat_share_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val transcript = messages.joinToString("\n\n") { message ->
            val time = Message.formatTime(message.timestamp)
            val header = if (time.isBlank()) message.role else "${message.role} ($time)"
            "$header:\n${message.body}"
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, transcript)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.menu_share_chat)))
    }

    private fun showHistory() {
        openHistory.launch(HistoryActivity.intent(this))
    }

    /**
     * Fire-and-forget, and only when leaving a conversation rather than
     * after every turn: MEMORY_UPDATE already writes each turn's exchange
     * as WORKING memory (see NodeExecutors) whenever memory is on, and
     * nothing ever turned that into anything durable or cleared it —
     * consolidate() existed but nothing called it, so working memory just
     * grew forever, unbounded, for the life of the process. Now that memory
     * persists across restarts too (FileMemoryStore), leaving that
     * unconsolidated would mean it grows forever on disk instead — this is
     * what actually distills a finished conversation into durable memories
     * and clears its working set, using whichever model this app would
     * otherwise answer with (see AppContainer's own comment on why).
     */
    private fun consolidatePreviousConversation(id: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { container.memory.consolidate(id) }
                .onFailure { error ->
                    container.appLog.record(
                        "MEMORY_CONSOLIDATE",
                        "conversation=$id consolidate() threw: ${error.javaClass.simpleName}: ${error.message}",
                    )
                }
        }
    }

    private fun startNewConversation() {
        consolidatePreviousConversation(conversationId)
        adapter.clear()
        conversationId = "chat-" + System.currentTimeMillis()
        sessionDocumentNames.clear()
        updateStatus()
    }

    private fun openConversation(conversation: Conversation) {
        consolidatePreviousConversation(conversationId)
        conversationId = conversation.id
        adapter.clear()
        conversation.messages.forEach { adapter.add(it.toMessage()) }
        binding.messages.scrollToPosition((adapter.itemCount - 1).coerceAtLeast(0))
        // Which documents were attached during this conversation isn't
        // persisted (see sessionDocumentNames' own comment) — reopening it
        // starts with none "active", falling back to ordinary lexical
        // memory search for anything attached here previously rather than
        // force-including it again.
        sessionDocumentNames.clear()
        updateStatus()
    }

    private fun persist() {
        val messages = adapter.messages()
        if (messages.isEmpty()) return
        val stored = messages.map { it.toStored() }
        history.save(
            Conversation(
                id = conversationId,
                title = ChatHistoryStore.titleFor(stored, getString(R.string.history_untitled_chat)),
                updatedAt = System.currentTimeMillis(),
                messages = stored,
                // Carried over rather than dropped: this runs after every
                // message, so building the record from scratch would quietly
                // undo a rename on the very next thing the user said.
                customTitle = history.load(conversationId)?.customTitle,
            ),
        )
    }

    private fun memoryTitle(): Int =
        if (container.settings.memoryEnabled) R.string.memory_on else R.string.memory_off

    private fun updateStatus() {
        val memory = getString(if (container.settings.memoryEnabled) R.string.status_memory_on else R.string.status_memory_off)
        // container.activeModelName, not settings.chatModel: that getter is
        // scoped to whichever provider is selected in the Settings dropdown
        // right now, independent of which providers are actually enabled —
        // showing a Gemini model name while only local was enabled was that
        // mismatch, not a sign the router itself was using Gemini.
        val files = if (sessionDocumentNames.isEmpty()) {
            ""
        } else {
            " · " + resources.getQuantityString(
                R.plurals.chat_status_files, sessionDocumentNames.size, sessionDocumentNames.size,
            )
        }
        // The switched-on adapters too: Roman could not tell from this line that the travel adapter was loaded.
        val modelName = container.activeModelName
        val adapters = runCatching { container.activeLoraAdapters(modelName) }.getOrDefault(emptyList())
            .map { java.io.File(it.path).nameWithoutExtension }
            .map { id -> if (ai.localstudio.app.models.LoraAdapters.byId(id)?.travelGuide == true) getString(R.string.chat_status_travel_adapter) else id }
        val model = if (adapters.isEmpty()) modelName else getString(R.string.chat_status_with_adapter, modelName, adapters.joinToString(" + "))
        binding.statusText.text = "$model · ${container.runtimeLabel} · $memory$files"
    }

    private fun send() {
        // Belt and suspenders on top of the disabled send button: a native
        // llama.cpp context is not safe to decode into from two calls at
        // once, so a second request slipping through while the first is
        // still in flight risks hanging the session rather than erroring —
        // exactly what "sent three messages, got zero replies, no error
        // either" looks like from the outside.
        if (isGenerating) return
        if (recorder.isRecording || isTranscribing) {
            // Reproduced on a real device: starting a local generation while
            // Whisper is still recording or transcribing pits two heavy CPU-
            // bound native calls against each other on the same cores —
            // measured as high as a 30x generation slowdown (1.1 tok/s
            // against this device's normal rate) and, more visibly, the
            // silence-based auto-stop and the transcription itself both
            // stretching out to minutes because the coroutines driving them
            // barely get scheduled. Blocking Send here is the mirror of mic
            // already being disabled during an active generation below —
            // the two heavy paths are now mutually exclusive by construction
            // instead of relying on either one finishing "fast enough".
            Toast.makeText(this, R.string.chat_busy_recording, Toast.LENGTH_SHORT).show()
            return
        }
        val text = binding.input.text?.toString()?.trim().orEmpty()
        // An attached image or document is itself the message for anyone
        // who just wants "look at this" answered — every other chat app
        // sends a picture with no caption the same way. Requiring typed
        // text on top of that turned attaching something into two steps
        // where one should do, and the second one added nothing the
        // attachment didn't already say.
        val hasAttachment = pendingImage != null || sessionDocumentNames.isNotEmpty()
        if (text.isEmpty() && !hasAttachment) return

        binding.input.setText("")
        GenerationKeepAliveService.askPermissionOnce(this)
        adapter.add(Message.user(text, imageDataUri = pendingImage?.uri))
        binding.messages.scrollToPosition(adapter.itemCount - 1)
        persist()
        isGenerating = true
        setBusy(true)

        // Everything already on screen except the turn just added above,
        // which the orchestrator already gets as `text` — without this the
        // model answers each message as if it were the start of a brand new
        // conversation, since memory recall only fires on an explicit
        // "remind me" style message, not on ordinary follow-ups.
        val history = adapter.messages()
            .dropLast(1)
            .filterNot { it.isError }
            .takeLast(MAX_HISTORY_TURNS)
            .map { ConversationTurn(it.role, it.body) }
        val attachedDocuments = sessionDocumentNames.toList()
        // Cleared immediately, same as the text field above: this turn owns
        // whatever was staged, and a lingering thumbnail after sending would
        // read as "still attached" for the next message too.
        val attachment: NodeValue = pendingImage?.let { NodeValue.Image(it) } ?: NodeValue.Empty
        clearPendingImage()

        // Read right before the request, not after: this is what makes
        // "какие провайдеры были разрешены" answerable for this exact turn
        // rather than for whatever the orchestrator happened to build last.
        container.appLog.record(
            "SEND",
            "enabledProviders=${container.settings.enabledProviderIds} route=${container.runtimeLabel}",
        )

        if (container.settings.compareMode) {
            val sources = container.compareCandidates()
            if (sources.size >= 2) {
                container.appLog.record("SEND_COMPARE", "sources=${sources.map { it.label }}")
                sendCompare(text, history, attachedDocuments, attachment, sources)
                return
            }
        }

        if (attachment == NodeValue.Empty && attachedDocuments.isEmpty() && sendTravel(text, history)) return
        sendChat(text, history, attachedDocuments, attachment)
    }

    /** An ordinary chat turn (also what a Gemma travel turn falls back to when it is not about places). */
    private fun sendChat(text: String, history: List<ConversationTurn>, attachedDocuments: List<String>, attachment: NodeValue) {
        generationJob = lifecycleScope.launch {
            // A placeholder bubble appears immediately, then grows in place
            // as chunks arrive — every runtime already streams token by
            // token underneath (see NodeExecutors.textGeneration), but until
            // now nothing surfaced that here: the whole answer only ever
            // appeared at once, at the very end, so a slow model looked
            // indistinguishable from a hung one for however long it ran.
            val startedAt = System.currentTimeMillis()
            adapter.add(Message.assistant(body = "…", details = null).copy(timestamp = startedAt))
            val placeholderIndex = adapter.lastIndex()
            binding.messages.scrollToPosition(placeholderIndex)

            val partial = MutableStateFlow<String?>(null)
            // Building the orchestrator here (rather than only inside the IO
            // block below, where it's called again — cheaply, via the same
            // signature cache) is what lets isLocalOnlyRoute reflect the
            // route this exact turn is about to run, before deciding whether
            // to bother sampling partial text below at all.
            container.orchestrator()
            val isLocalOnlyRoute = container.isLocalOnlyRoute
            // Sampled on a timer, not one render per chunk: a model can
            // produce several tokens per hundred milliseconds, and each
            // render re-parses the whole accumulated answer as markdown
            // (MessageAdapter.onBindViewHolder) — doing that on every single
            // chunk competes on the same main-thread queue as the Stop
            // button's own click, which is exactly the kind of contention
            // that can make Stop feel unresponsive during a fast stream.
            // Sampling bounds that load to a fixed rate regardless of how
            // fast the model actually streams. Only worth doing at all for a
            // local-only route — a cloud call answers in seconds, so this
            // just waits for the finished result below and renders it once.
            val renderJob = if (isLocalOnlyRoute) {
                launch {
                    var lastRendered: String? = null
                    while (isActive) {
                        val text = partial.value
                        if (text != null && text != lastRendered) {
                            adapter.update(placeholderIndex, Message.assistant(body = text, details = null).copy(timestamp = startedAt))
                            lastRendered = text
                        }
                        delay(RENDER_INTERVAL_MS)
                    }
                }
            } else {
                // Real device report: an AICore-only route (isLocalOnlyRoute
                // only recognizes LLAMA_CPP, so an AICore candidate falls
                // into this branch same as a cloud one) answers in a single
                // non-streaming blob that can genuinely take over a minute —
                // see sendCompare's own identical ticker and its doc comment
                // for the same gap in the compare-mode path. A plain cloud
                // reply finishes before this ticker's first second, so it
                // costs nothing there.
                launch {
                    var seconds = 0
                    while (isActive) {
                        delay(1_000L)
                        seconds++
                        adapter.update(
                            placeholderIndex,
                            Message.assistant(body = getString(R.string.chat_compare_waiting_elapsed, seconds), details = null)
                                .copy(timestamp = startedAt),
                        )
                    }
                }
            }

            val orchestrator = container.orchestrator()
            // Real device report: generation collapsed to 1.8 tok/s and
            // translation never finished at all right after the app fell out
            // of the foreground LRU bucket (screen off or backgrounded) —
            // Android throttles CPU hard for a process in that state, which
            // no in-process thread priority can undo. Only for a local route:
            // a cloud call is network-bound, not CPU-bound, and unaffected.
            val keepAlive = container.isLocalOnlyRoute
            if (keepAlive) GenerationKeepAliveService.begin(this@ChatActivity)
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        // A hang anywhere below this — native, network, wherever
                        // — must not be silent forever. Cancelling here at least
                        // frees the UI to try again instead of the send button
                        // staying disabled with nothing to explain why.
                        container.heavyOperations.track { withOperationTimeout(GENERATION_TIMEOUT_MS, GENERATION_DEADLINE_MS) {
                            orchestrator.handle(
                                UserRequest(
                                    conversationId = conversationId,
                                    text = text,
                                    attachment = attachment,
                                    memoryEnabled = container.settings.memoryEnabled,
                                    history = history,
                                    attachedDocuments = attachedDocuments,
                                ),
                                onPartialText = { partial.value = it },
                            )
                        } }
                    }
                }
            } finally {
                if (keepAlive) GenerationKeepAliveService.end(this@ChatActivity)
            }
            renderJob?.cancel()
            isGenerating = false
            generationJob = null
            setBusy(false)
            if (stoppedByUser) {
                stoppedByUser = false
                adapter.update(placeholderIndex, Message.error(body = getString(R.string.chat_stopped), details = null))
                binding.messages.scrollToPosition(adapter.itemCount - 1)
                persist()
                return@launch
            }
            result
                .onSuccess { answer ->
                    // FallbackTextRuntime already embeds "Ответ от: <label>"
                    // whenever 2+ candidates are configured (any cloud
                    // provider, via its own model rotation, counts as 2+).
                    // The one case that bypasses it — exactly one candidate,
                    // i.e. pure local-only — gets the same line added here
                    // instead, so an answer is never shown with no
                    // indication at all of which model actually produced it.
                    val body = answer.text.ifBlank { getString(R.string.chat_empty_answer) }.let { answerText ->
                        container.soleAnswererLabel?.let { label -> "$answerText\n\n---\n$ANSWERED_BY_LABEL$label" } ?: answerText
                    }
                    adapter.update(
                        placeholderIndex,
                        Message.assistant(
                            body = body,
                            details = buildString {
                                append(answer.plan.capabilities.joinToString(", ") { it.id })
                                answer.context?.let { append(" · ").append(getString(R.string.chat_detail_context_fragments, it.fragments.size)) }
                                if (answer.droppedFragments > 0) append(getString(R.string.chat_detail_dropped, answer.droppedFragments))
                                append(" · ").append(getString(R.string.chat_detail_duration_ms, answer.trace.sumOf { it.durationMs }))
                            },
                        ),
                    )
                }
                .onFailure { error ->
                    val body = if (error is OperationTimeoutException) {
                        getString(R.string.chat_timeout_message, error.limitMs / 1000)
                    } else if (error is kotlinx.coroutines.TimeoutCancellationException) {
                        getString(R.string.chat_timeout_message, GENERATION_TIMEOUT_MS / 1000)
                    } else {
                        error.message ?: error.toString()
                    }
                    container.appLog.record("GENERATION_ERROR", "${error.javaClass.simpleName}: $body")
                    // A fallback chain (see FallbackTextRuntime) can stream
                    // real, useful text from one candidate before a LATER
                    // candidate's failure ends the whole turn — e.g. Groq
                    // answers in full, then Gemini is tried as a second
                    // opinion and its connection drops mid-stream. That text
                    // already reached the screen; replacing the bubble with a
                    // bare error message threw it away and left the user
                    // looking at an answer that had visibly existed a moment
                    // earlier. Whatever streamed is kept, with the failure
                    // noted underneath instead of overwriting it.
                    val partialText = partial.value
                    if (!partialText.isNullOrBlank()) {
                        adapter.update(
                            placeholderIndex,
                            Message.assistant(body = "$partialText\n\n---\n⚠ $body", details = error.javaClass.simpleName),
                        )
                    } else {
                        adapter.update(placeholderIndex, Message.error(body = body, details = error.javaClass.simpleName))
                    }
                }
            binding.messages.scrollToPosition(adapter.itemCount - 1)
            persist()
        }
    }

    /**
     * Same reasoning as send()'s own onFailure handler: a source that
     * streamed real, useful text before failing (a truncated-by-length
     * answer, a connection dropped mid-stream) had that text already reach
     * [partial] via onPartialText — replacing it outright with a bare error
     * string would throw away an answer that visibly existed a moment
     * earlier. Whatever streamed is kept, with the failure noted underneath.
     */
    private fun withPartial(partial: String?, errorBody: String): String =
        if (!partial.isNullOrBlank()) "$partial\n\n---\n⚠ $errorBody" else errorBody

    /**
     * Settings.compareMode's parallel path: every enabled source gets its
     * own single-candidate Orchestrator (see AppContainer.compareCandidates)
     * and runs independently instead of being tried as a fallback chain —
     * one answer completing does not stop or skip the others. Each source
     * gets its own bubble the moment it finishes, not one shared bubble all
     * of them fill in — that made every source's text copy together as a
     * single blob, with no way to grab just one answer.
     */
    private fun sendCompare(
        text: String,
        history: List<ConversationTurn>,
        attachedDocuments: List<String>,
        attachment: NodeValue,
        sources: List<AppContainer.CompareSource>,
    ) {
        generationJob = lifecycleScope.launch {
            // Same reasoning as send()'s own keepAlive — one shared flag for
            // the whole batch, since a local source and a cloud one can run
            // side by side here and only the local one needs it.
            val keepAlive = sources.any { it.isLocal }
            if (keepAlive) GenerationKeepAliveService.begin(this@ChatActivity)
            try {
                // A placeholder per source, all added up front on Main before
                // any async work starts (so no two sources ever race to
                // mutate the adapter) — then each grows in place as its own
                // chunks arrive, same reasoning as the single-source send():
                // compare mode already means waiting on the slowest of
                // several candidates, so an answer streaming in as it's
                // produced matters even more here than in the ordinary path.
                val startedAt = System.currentTimeMillis()
                val placeholderIndexes = sources.map { (label, _, _) ->
                    adapter.add(Message.assistant(body = "**$label:**\n…", details = null).copy(timestamp = startedAt))
                    adapter.lastIndex()
                }
                binding.messages.scrollToPosition(adapter.itemCount - 1)

                val jobs = sources.mapIndexed { index, (label, orchestrator, isLocal, hideOnFailure) ->
                    val placeholderIndex = placeholderIndexes[index]
                    async(Dispatchers.IO) {
                        val partial = MutableStateFlow<String?>(null)
                        // Sampled on a timer, same reasoning as send()'s
                        // renderJob: a per-chunk markdown re-render on the
                        // main thread competes with the Stop button's click
                        // for the same queue, and compare mode runs several
                        // of these at once. Only worth doing at all for a
                        // local source — a cloud call is fast enough end to
                        // end that streaming it in adds nothing but redraw
                        // churn, so a non-local source just waits for the
                        // finished answer below and renders it once.
                        val renderJob = if (isLocal) {
                            launch(Dispatchers.Main) {
                                var lastRendered: String? = null
                                while (isActive) {
                                    val text = partial.value
                                    if (text != null && text != lastRendered) {
                                        adapter.update(
                                            placeholderIndex,
                                            Message.assistant(body = "**$label:**\n$text", details = null).copy(timestamp = startedAt),
                                        )
                                        lastRendered = text
                                    }
                                    delay(RENDER_INTERVAL_MS)
                                }
                            }
                        } else {
                            // Real device report: a non-local source with no
                            // incremental output at all (AICore's Prompt API
                            // — see AiCoreRuntime — answers in one final blob,
                            // never a stream of chunks the way llama.cpp or a
                            // cloud SSE response does) left the "…" placeholder
                            // completely static while its actual answer took
                            // over 80 real seconds — indistinguishable from a
                            // hang, the exact same silent-long-wait complaint
                            // that AiCoreTestActivity's own progress/cancel
                            // handling exists to fix, just this time in the
                            // real chat flow instead of the smoke-test screen.
                            // A once-a-second elapsed-time tick costs nothing
                            // for an ordinary cloud reply (it finishes before
                            // the first tick), and turns a multi-minute AICore
                            // wait into something visibly still working.
                            launch(Dispatchers.Main) {
                                var seconds = 0
                                while (isActive) {
                                    delay(1_000L)
                                    seconds++
                                    adapter.update(
                                        placeholderIndex,
                                        Message.assistant(
                                            body = "**$label:**\n" + getString(R.string.chat_compare_waiting_elapsed, seconds),
                                            details = null,
                                        ).copy(timestamp = startedAt),
                                    )
                                }
                            }
                        }
                        // Deliberately not a blanket runCatching: a per-source
                        // timeout must render as this source's own error while
                        // the others keep going, but a real cancellation (the
                        // Stop button, or this whole turn's coroutine being
                        // torn down) must propagate and actually stop this
                        // source instead of being swallowed and rendered as
                        // just another error — the exact bug just fixed in
                        // FallbackTextRuntime for the sequential fallback path.
                        var failed = false
                        val rendered = try {
                            // Queueing on the device-memory gate (behind AICore
                            // or another local source) is excluded from this
                            // source's own budget — see withOperationTimeout.
                            val answer = container.heavyOperations.track { withOperationTimeout(GENERATION_TIMEOUT_MS, GENERATION_DEADLINE_MS) {
                                orchestrator.handle(
                                    UserRequest(
                                        conversationId = conversationId,
                                        text = text,
                                        attachment = attachment,
                                        memoryEnabled = container.settings.memoryEnabled,
                                        history = history,
                                        attachedDocuments = attachedDocuments,
                                    ),
                                    onPartialText = { partial.value = it },
                                )
                            } }
                            answer.text.ifBlank { getString(R.string.chat_empty_answer) }
                        } catch (e: OperationTimeoutException) {
                            failed = true
                            container.appLog.record("GENERATION_ERROR", "$label: ${e.message}")
                            withPartial(partial.value, getString(R.string.chat_compare_timeout_error, e.limitMs / 1000))
                        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                            failed = true
                            container.appLog.record("GENERATION_ERROR", "$label: timeout after ${GENERATION_TIMEOUT_MS}ms")
                            withPartial(partial.value, getString(R.string.chat_compare_timeout_error, GENERATION_TIMEOUT_MS / 1000))
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failed = true
                            container.appLog.record("GENERATION_ERROR", "$label: ${e.javaClass.simpleName}: ${e.message}")
                            withPartial(partial.value, getString(R.string.chat_compare_generic_error, e.message ?: e.toString()))
                        } finally {
                            // In a finally, not just after the try: the
                            // CancellationException branch above rethrows
                            // rather than falling through to the line after
                            // this block, and that render collector must
                            // still stop either way.
                            renderJob?.cancel()
                        }
                        // hideOnFailure (Gemini Nano, see CompareSource's doc
                        // comment) means a failed bubble is noise, not a
                        // result — so the placeholder is left untouched here
                        // (never shown with error text) and dropped in the
                        // batch pass below, once every source has settled and
                        // removing it can't shift another still-running
                        // source's own placeholderIndex out from under it.
                        val hide = failed && hideOnFailure
                        withContext(Dispatchers.Main) {
                            if (!hide) {
                                adapter.update(placeholderIndex, Message.assistant(body = "**$label:**\n$rendered", details = null).copy(timestamp = startedAt))
                                binding.messages.scrollToPosition(adapter.itemCount - 1)
                            }
                            // Persisted the moment THIS source finishes, not
                            // only once every source has: a native crash in
                            // one candidate (llama.cpp, most often the local
                            // one) kills the process outright and nothing
                            // Kotlin-level runs afterward, including whatever
                            // was waiting for jobs.awaitAll() below. Without
                            // this, an already-successful Groq/Gemini answer
                            // sitting only in the adapter's in-memory list —
                            // never written to disk — was wiped on relaunch
                            // and replaced with the generic "no reply"
                            // placeholder (see the INTERRUPTED_TURN handling
                            // in onCreate), even though it had already been
                            // shown on screen before the crash.
                            persist()
                        }
                        hide
                    }
                }
                val hideFlags = jobs.awaitAll()
                if (hideFlags.any { it }) {
                    withContext(Dispatchers.Main) {
                        // Highest index first so removing one doesn't shift
                        // the position of another not-yet-removed one.
                        placeholderIndexes.indices.reversed().forEach { i ->
                            if (hideFlags[i]) adapter.remove(placeholderIndexes[i])
                        }
                        persist()
                    }
                }
            } finally {
                isGenerating = false
                generationJob = null
                setBusy(false)
                stoppedByUser = false
                persist()
                if (keepAlive) GenerationKeepAliveService.end(this@ChatActivity)
            }
        }
        isGenerating = true
        setBusy(true)
    }

    private fun ingestDocument(uri: Uri) {
        lifecycleScope.launch {
            val name = DocumentIngest.fileName(this@ChatActivity, uri).ifBlank { getString(R.string.chat_default_file_name) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = DocumentIngest.extractText(this@ChatActivity, uri)
                    DocumentIngest.chunk(text)
                }
            }
            result
                .onSuccess { chunks ->
                    container.rememberDocument(name, chunks, conversationId)
                    container.settings.memoryEnabled = true
                    if (name !in sessionDocumentNames) sessionDocumentNames += name
                    invalidateOptionsMenu()
                    updateStatus()
                    Toast.makeText(this@ChatActivity, getString(R.string.chat_attach_added, name, chunks.size), Toast.LENGTH_SHORT).show()
                }
                .onFailure { error ->
                    container.appLog.record("ATTACH_ERROR", "${error.javaClass.simpleName}: ${error.message ?: error}")
                    Toast.makeText(
                        this@ChatActivity,
                        getString(R.string.chat_attach_failed, error.message ?: error.toString()),
                        Toast.LENGTH_LONG,
                    ).show()
                }
        }
    }

    /**
     * A GGUF/LiteRT-LM model never sees this — every local runtime ignores
     * [ai.localstudio.core.runtime.GenerationRequest.images] entirely — so
     * this is gated on at least one *enabled* provider actually accepting
     * vision content, checked before doing any work rather than staging an
     * image the eventual answer will silently ignore.
     */
    private fun attachImage(uri: Uri) {
        // CloudProvider.visionCapable answers this correctly for a cloud
        // provider (a fixed property of the API), but local's own vision
        // support isn't fixed at all — it depends on which specific model
        // is installed and whether its projector downloaded (see
        // AppContainer.localVisionAvailable's own comment). Checking the
        // static flag for "local" here meant this refused an image outright
        // — "none of the enabled models understands images" — for a model
        // that, in fact, did.
        val visionAvailable = container.settings.enabledProviderIds.any { id ->
            if (id == CloudProviders.LOCAL.id) container.localVisionAvailable() else CloudProviders.byId(id).visionCapable
        }
        if (!visionAvailable) {
            // A dialog, not a Toast: this explains *why* and what to do
            // about it, and a Toast — gone in a few seconds regardless of
            // length, easy to miss entirely if the message is mid-scroll or
            // the keyboard just opened — isn't something a user can go back
            // and actually read once it's dismissed itself.
            AlertDialog.Builder(this)
                .setTitle(R.string.chat_attach_image_no_vision_title)
                .setMessage(R.string.chat_attach_image_no_vision)
                .setPositiveButton(R.string.dialog_ok, null)
                .show()
            return
        }
        lifecycleScope.launch {
            val name = DocumentIngest.fileName(this@ChatActivity, uri).ifBlank { getString(R.string.chat_default_image_name) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val originalBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw java.io.IOException(getString(R.string.error_could_not_open_file))
                    if (originalBytes.size > MAX_IMAGE_BYTES) {
                        throw java.io.IOException(
                            getString(
                                R.string.chat_attach_image_too_large,
                                getString(R.string.unit_mb, "%.1f".format(Locale.US, originalBytes.size / 1_000_000.0)),
                            ),
                        )
                    }

                    // BitmapFactory ignores the orientation tag entirely — it
                    // decodes raw pixels as stored, not as the photo should be
                    // viewed. A phone camera routinely saves landscape byte
                    // order with a rotate-90 tag rather than pre-rotated
                    // pixels, so skipping this would silently hand the model
                    // (and the sent-message thumbnail) a sideways photo.
                    val rotationDegrees = runCatching {
                        ExifInterface(java.io.ByteArrayInputStream(originalBytes)).rotationDegrees
                    }.getOrDefault(0)

                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size, bounds)
                    var sampleSize = 1
                    while (bounds.outWidth / (sampleSize * 2) >= MAX_IMAGE_DIMENSION ||
                        bounds.outHeight / (sampleSize * 2) >= MAX_IMAGE_DIMENSION
                    ) {
                        sampleSize *= 2
                    }
                    val decoded = BitmapFactory.decodeByteArray(
                        originalBytes, 0, originalBytes.size,
                        BitmapFactory.Options().apply { inSampleSize = sampleSize },
                    ) ?: throw java.io.IOException(getString(R.string.error_could_not_decode_image))

                    val oriented = if (rotationDegrees != 0) {
                        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                            .also { if (it !== decoded) decoded.recycle() }
                    } else decoded

                    val longestSide = maxOf(oriented.width, oriented.height)
                    val scaled = if (longestSide > MAX_IMAGE_DIMENSION) {
                        val scale = MAX_IMAGE_DIMENSION.toFloat() / longestSide
                        Bitmap.createScaledBitmap(
                            oriented,
                            (oriented.width * scale).toInt().coerceAtLeast(1),
                            (oriented.height * scale).toInt().coerceAtLeast(1),
                            true,
                        ).also { if (it !== oriented) oriented.recycle() }
                    } else oriented
                    val width = scaled.width
                    val height = scaled.height

                    val jpegBytes = java.io.ByteArrayOutputStream().use { stream ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, IMAGE_JPEG_QUALITY, stream)
                        stream.toByteArray()
                    }
                    scaled.recycle()

                    // A content:// URI means nothing outside this process —
                    // core/openai are plain JVM with no Context to resolve
                    // it, so the image is embedded as a self-contained data
                    // URI right here rather than threading Android-specific
                    // access down through the runtime layer. Downscaled
                    // first: a local vision model's encode cost scales with
                    // resolution — a raw phone-camera photo (several
                    // megapixels, and some vision models tile a large image
                    // into several crops before encoding) turned a single
                    // image turn into a multi-minute, largely uncancellable
                    // native call on a real device. The same downscale also
                    // shrinks a cloud upload for no quality most vision APIs
                    // would keep anyway — they downscale server-side too.
                    val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
                    ImageRef(uri = "data:image/jpeg;base64,$base64", widthPx = width, heightPx = height)
                }
            }
            result
                .onSuccess { ref ->
                    pendingImage = ref
                    binding.pendingImageLabel.text = getString(R.string.chat_attach_image_pending, name)
                    binding.pendingImageRow.visibility = android.view.View.VISIBLE
                }
                .onFailure { error ->
                    container.appLog.record("ATTACH_ERROR", "${error.javaClass.simpleName}: ${error.message ?: error}")
                    Toast.makeText(
                        this@ChatActivity,
                        getString(R.string.chat_attach_image_read_failed, error.message ?: error.toString()),
                        Toast.LENGTH_LONG,
                    ).show()
                }
        }
    }

    private fun clearPendingImage() {
        pendingImage = null
        binding.pendingImageRow.visibility = android.view.View.GONE
    }

    private fun onMicClicked() {
        if (recorder.isRecording) {
            toggleRecording()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            toggleRecording()
        } else {
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun toggleRecording() {
        if (!recorder.isRecording) {
            val seed = container.installedWhisperSeed(container.settings.whisperModelId)
            if (seed == null) {
                Toast.makeText(this, R.string.chat_mic_no_model, Toast.LENGTH_LONG).show()
                return
            }
            // Symmetric with WhisperEngine releasing itself once a
            // transcription is done: a local LLM left resident from an
            // earlier turn would otherwise compete with Whisper for the
            // same RAM the moment it loads for this recording's final pass.
            // Skipped while a turn is actually generating — nothing here
            // should force-evict a model something else is using right now,
            // though evictIdle() itself would just no-op on it either way.
            if (!isGenerating) lifecycleScope.launch { container.releaseLocalModels() }
            recordingPrefix = binding.input.text?.toString().orEmpty()
            micLanguageHint = detectSpokenLanguage()
            recorder.start()
            binding.micButton.setIconResource(R.drawable.ic_stop)
            binding.statusText.text = getString(R.string.chat_recording)
            startPreviewLoop()
            return
        }

        finalizeRecording()
    }

    /**
     * What language whisper.cpp is told to expect, instead of "auto" — see
     * WhisperTranscriber's own doc comment for why "auto" specifically hurts
     * the live preview loop. The device's system language was the first
     * thing tried here, but that is which language Android's own menus are
     * in, not which language is actually being typed and spoken in THIS
     * chat — someone can easily run a phone in English and mostly write
     * Russian, or vice versa, or simply be having a Russian conversation
     * with a model on an English-language device. The conversation already
     * sitting on screen says directly what's being spoken far more
     * reliably than a device-wide setting ever could: any Cyrillic already
     * typed or answered in this chat means Russian, any other conversation
     * text at all means English (the two languages this app's own UI is
     * localized into and the only ones worth risking a wrong guess over),
     * and a chat with nothing typed yet at all falls back to "auto" — there
     * is simply no evidence yet to go on.
     */
    private fun detectSpokenLanguage(): String {
        val text = buildString {
            append(binding.input.text ?: "")
            adapter.messages().takeLast(6).forEach { append(' ').append(it.body) }
        }
        if (text.any { it in 'Ѐ'..'ӿ' }) return "ru"
        if (text.any { it.isLetter() }) return "en"
        return "auto"
    }

    /**
     * Stops recording and runs the one accurate transcription pass — called
     * either from a manual tap on the mic button, or automatically once
     * [AudioRecorder.shouldFinalize] reports the documented pause (2s of
     * silence after speech) or the 25s window filling up, so a turn does not
     * require tapping stop at all if the pause is left to do it.
     */
    private fun finalizeRecording() {
        previewJob?.cancel()
        previewJob = null
        // Tiny is done for this recording the moment it stops — freed here
        // rather than left resident until the next one, for the same reason
        // the main engine is freed below.
        container.whisperPreviewEngine.release()
        val audio = recorder.stop()
        binding.micButton.setIconResource(R.drawable.ic_mic)
        updateStatus()
        val seed = container.installedWhisperSeed(container.settings.whisperModelId) ?: return

        // WhisperEngine holds one native handle at a time with no locking of
        // its own — it was never meant to be called from two coroutines at
        // once. Nothing used to stop that: recorder.isRecording goes false
        // the instant recorder.stop() returns above, well before this
        // transcription actually finishes, so tapping the mic again while it
        // was still running started a *second* recording that could reach
        // its own finalizeRecording — and so its own transcribe() call on
        // the very same engine — while the first one was still inside
        // whisper_full() or, worse, right as its own release() below freed
        // the handle the first call was still using. A used-after-freed
        // native context is exactly a crash with no exception and no clean
        // error, which is what tapping mic, mic again, then stop produced.
        // Disabling the button for the duration closes that window outright
        // rather than trying to make concurrent access to it safe.
        // Whatever the field holds the instant recording stops — the preview
        // loop's last update, ordinarily. This transcription can take far
        // longer than usual (CPU contention with an active local generation
        // stretches it from seconds to over a minute — see send()'s own
        // guard against that), long enough that a user who gets impatient
        // and types their own message in the meantime must not have it
        // clobbered the moment the real transcription finally lands.
        val textBeforeTranscribing = binding.input.text?.toString().orEmpty()
        binding.micButton.isEnabled = false
        isTranscribing = true
        lifecycleScope.launch {
            try {
                binding.statusText.text = getString(R.string.chat_transcribing)
                val result = withContext(Dispatchers.Default) {
                    runCatching { container.heavyOperations.track { container.whisperEngine.transcribe(seed, audio, micLanguageHint) } }
                }
                // Freed immediately after this one transcription, not kept
                // warm for next time: the very next thing that happens is
                // usually Send, which loads (or already has loaded) a local
                // LLM, and a multi-hundred-MB-to-GB Whisper model sitting
                // resident at the same time is exactly the kind of memory
                // pressure a native crash looks like from the outside, with
                // no exception and no clean error to explain it. Costs a
                // reload (from disk, a second or so for Turbo) on the next
                // recording; worth it over risking that.
                container.whisperEngine.release()
                updateStatus()
                result
                    .onSuccess { text ->
                        val untouchedSinceStop = binding.input.text?.toString().orEmpty() == textBeforeTranscribing
                        if (text.isNotBlank() && untouchedSinceStop) setInputText(text)
                        // else: the user already typed their own message
                        // while this ran — trusting their edit over a
                        // transcription that arrived a minute late is the
                        // whole point of textBeforeTranscribing above.
                    }
                    .onFailure { error ->
                        container.appLog.record("MIC_TRANSCRIBE_ERROR", "${error.javaClass.simpleName}: ${error.message ?: error}")
                        Toast.makeText(this@ChatActivity, error.message ?: error.toString(), Toast.LENGTH_LONG).show()
                    }
            } finally {
                binding.micButton.isEnabled = true
                isTranscribing = false
            }
        }
    }

    /**
     * Re-transcribes the recording so far with the small, fast Tiny model
     * every couple of seconds — never the model actually selected for the
     * final pass, which may be far larger and take many seconds per call on
     * its own. Running that repeatedly during recording would queue up
     * overlapping multi-second calls instead of ever feeling live; Tiny is
     * fast enough that "re-run the whole thing so far" reads as continuous.
     *
     * Also watches for [AudioRecorder.shouldFinalize] — the documented
     * pause-based end of an utterance — and finalizes automatically rather
     * than only ever reacting to a manual tap on stop.
     */
    private fun startPreviewLoop() {
        val previewSeed = WhisperModels.byId(WhisperModels.TINY_ID) ?: return
        val previewAvailable = container.whisperStore.isInstalled(previewSeed)

        previewJob = lifecycleScope.launch {
            // Shorter than the steady-state interval: a short utterance can
            // otherwise end (stop tapped) before the first cycle ever
            // completes, which is indistinguishable from the preview not
            // working at all.
            kotlinx.coroutines.delay(PREVIEW_FIRST_DELAY_MS)
            while (recorder.isRecording) {
                if (recorder.shouldFinalize) {
                    finalizeRecording()
                    return@launch
                }
                if (previewAvailable) {
                    val snapshot = recorder.snapshot()
                    if (snapshot.isNotEmpty()) {
                        val partial = runCatching {
                            container.heavyOperations.track {
                                container.whisperPreviewEngine.transcribe(previewSeed, snapshot, micLanguageHint)
                            }
                        }.getOrNull()
                        if (!partial.isNullOrBlank()) setInputText(partial)
                    }
                }
                if (!recorder.isRecording) break
                kotlinx.coroutines.delay(PREVIEW_INTERVAL_MS)
            }
        }
    }

    private fun setInputText(recognized: String) {
        val text = if (recordingPrefix.isBlank()) recognized else "$recordingPrefix $recognized"
        binding.input.setText(text)
        binding.input.setSelection(text.length)
    }

    private var travelAnswerer: ai.localstudio.app.travel.TravelGuideAnswerer? = null

    /**
     * The chat's turn when its only model is TravelModel (the travel guide's
     * fine-tune): that model answers from retrieved venue cards and refuses
     * everything else, so a plain chat turn got "I don't have verified
     * information" for every message. A message naming one of the guide's
     * cities (typos forgiven: "Pristine", "Colombia"), or following up on
     * one named earlier, goes the Travel guide's way: retrieval, then the
     * model with the cards. Anything else gets a short note on what to ask,
     * instantly, without running the model. False for every other model.
     */
    private fun sendTravel(text: String, history: List<ConversationTurn>): Boolean {
        val data = runCatching { ai.localstudio.app.travel.TravelGuideAnswerer.loadData(this) }.getOrNull() ?: return false
        if (!container.chatUsesTravelModel(data.modelRepo)) {
            if (container.chatUsesTravelAdapter(data.modelRepo)) return sendTravelFullModel(text, history, data)
            val seed = container.chatLocalSeed(data.modelRepo) ?: return false
            return sendTravelAnyModel(text, history, data, seed)
        }
        val answerer = travelAnswerer ?: ai.localstudio.app.travel.TravelGuideAnswerer(container, data).also { travelAnswerer = it }
        val direct = answerer.cities.find(text)
        val match = direct ?: history.asReversed()
            .filter { it.role == Message.ROLE_USER }
            .firstNotNullOfOrNull { answerer.cities.find(it.text) }
        val startedAt = System.currentTimeMillis()
        // An answer that needs no model: shown at once, like any reply.
        fun reply(body: String, why: String): Boolean {
            container.appLog.record("TRAVEL_CHAT", why)
            adapter.add(Message.assistant(body = body, details = null).copy(timestamp = startedAt))
            binding.messages.scrollToPosition(adapter.itemCount - 1)
            persist()
            isGenerating = false
            setBusy(false)
            return true
        }
        val intro = getString(R.string.travel_chat_intro, data.cities.joinToString(", "))
        val exampleCity = match?.city ?: data.cities.first()
        when (answerer.inputCheck.check(text)) {
            ai.localstudio.app.travel.TravelInputCheck.Verdict.GREETING ->
                return reply(match?.let { getString(R.string.travel_greeting, it.city) } ?: intro, "greeting: guide note")
            ai.localstudio.app.travel.TravelInputCheck.Verdict.NOT_ENGLISH ->
                return reply(getString(R.string.travel_not_english, exampleCity), "not English: asked to rephrase")
            ai.localstudio.app.travel.TravelInputCheck.Verdict.UNCLEAR ->
                return reply(getString(R.string.travel_unclear, exampleCity), "unclear message: asked to rephrase")
            ai.localstudio.app.travel.TravelInputCheck.Verdict.OK -> Unit
        }
        if (match == null) return reply(intro, "no city in the message: guide note")
        val question = if (direct != null && direct.exact) answerer.cities.normalize(text, direct) else text
        answerer.retrieverFor(match.city).offTopic(question, match.city)?.let { topic ->
            return reply(getString(R.string.travel_off_topic, match.city, topic), "${match.city}: off-topic question ($topic), fixed note")
        }
        val retrieved = answerer.retrieverFor(match.city).forPrompt(question, match.city)
        container.appLog.record("TRAVEL_CHAT", "${match.city}: ${question.length} chars, cards ${retrieved.venues.map { it.venue.id }}")
        runTravelTurn(answerer, retrieved, question, match.city, startedAt)
        return true
    }

    /** Where a chat message points: a city with places on the phone, or a place with no map here yet. */
    private sealed class TravelTarget {
        data class Found(val city: String) : TravelTarget()
        data class NoMap(val place: String) : TravelTarget()
    }

    /**
     * The city or downloaded area [text] is about: one of the guide's cities, or a map downloaded on
     * the phone ("what to do with kids in Sochi?"), named in the message or earlier in the conversation.
     * A real place of the site's list with no map here ("Colombia", a country, not a typo of Colombo)
     * is [TravelTarget.NoMap]: another city's places would be a wrong answer.
     */
    private fun travelTargetOf(text: String, history: List<ConversationTurn>, answerer: ai.localstudio.app.travel.TravelGuideAnswerer): TravelTarget? {
        val fold = ai.localstudio.app.travel.CityCatalog::fold
        fun named(t: String): TravelTarget? {
            val areas = ai.localstudio.app.travel.CityMapPacks.installedAreas(this)
            // A downloaded area by its own name, the longest first: "Sri Jayawardenepura Kotte" before "Kotte".
            areas.sortedByDescending { it.length }.firstOrNull { area ->
                Regex("(^|[^\\p{L}])" + Regex.escape(fold(area)) + "($|[^\\p{L}])").containsMatchIn(fold(t))
            }?.let { return TravelTarget.Found(it) }
            val place = ai.localstudio.app.travel.CityCatalog.namedPlace(this, t)
            val guide = answerer.cities.find(t)
            if (guide != null) {
                // The guide's spelling help ("Pristine", "Kolomba") but never over a real place of another name.
                val real = place?.takeIf { fold(it) != fold(guide.city) && fold(guide.word).let { w -> w == fold(it) || fold(it).contains(w) } }
                if (real == null) return TravelTarget.Found(guide.city)
            }
            if (place != null) {
                return if (ai.localstudio.app.travel.CityMapPacks.isInstalled(this, place)) TravelTarget.Found(place) else TravelTarget.NoMap(place)
            }
            return null
        }
        named(text)?.let { return it }
        return history.asReversed().filter { it.role == Message.ROLE_USER }
            .firstNotNullOfOrNull { turn -> (named(turn.text) as? TravelTarget.Found) }
    }

    /** Asking about places: kids, what to do or see, where to go or eat. Mentioning a city in passing is not. */
    private val PLACES_QUESTION = Regex(
        "\\b(kids?|children|child|family|families|visit|see|do|go|places?|attractions?|museums?|parks?|zoo|playgrounds?|eat|restaurants?|cafes?|beach|things)\\b",
        RegexOption.IGNORE_CASE,
    )

    /**
     * The chat's turn on any downloaded model (Qwen, LFM, Gemma without the adapter...) when the message
     * is about a guide city or a downloaded area: the places found there go to that same model as context,
     * the Travel guide's way, so it answers from them. Roman asked about Sochi with Qwen 0.8B and got his
     * question back: the model had been sent the question alone. Anything else is an ordinary chat turn.
     */
    private fun sendTravelAnyModel(
        text: String,
        history: List<ConversationTurn>,
        data: ai.localstudio.app.travel.TravelGuideData,
        seed: ai.localstudio.app.models.LocalModelSeed,
    ): Boolean {
        val answerer = travelAnswerer ?: ai.localstudio.app.travel.TravelGuideAnswerer(container, data).also { travelAnswerer = it }
        val startedAt = System.currentTimeMillis()
        val city = when (val target = travelTargetOf(text, history, answerer)) {
            null -> return false
            is TravelTarget.Found -> target.city
            is TravelTarget.NoMap -> {
                if (!PLACES_QUESTION.containsMatchIn(text)) return false
                container.appLog.record("TRAVEL_CHAT", "${target.place}: no map on the phone, said so (${seed.title})")
                val link = "localai://map?city=" + android.net.Uri.encode(target.place) + "&ids="
                adapter.add(Message.assistant(body = getString(R.string.travel_chat_no_map, target.place, link), details = null).copy(timestamp = startedAt))
                binding.messages.scrollToPosition(adapter.itemCount - 1)
                persist()
                isGenerating = false
                setBusy(false)
                return true
            }
        }
        generationJob = lifecycleScope.launch {
            val retriever = withContext(Dispatchers.Default) { answerer.retrieverFor(city) }
            val topic = retriever.offTopic(text, city)
            val retrieved = if (topic == null) withContext(Dispatchers.Default) { retriever.forPrompt(text, city) } else null
            if (retrieved == null || retrieved.venues.isEmpty() || stoppedByUser) {
                container.appLog.record("TRAVEL_CHAT", "$city: ${topic?.let { "off-topic ($it)" } ?: "no places found"}, ordinary chat turn (${seed.title})")
                if (stoppedByUser) {
                    stoppedByUser = false
                    isGenerating = false
                    setBusy(false)
                } else {
                    sendChat(text, history, emptyList(), NodeValue.Empty)
                }
                return@launch
            }
            container.appLog.record("TRAVEL_CHAT", "$city: ${text.length} chars, cards ${retrieved.venues.map { it.venue.id }} (${seed.title})")
            runTravelTurn(answerer, retrieved, text, city, startedAt, seed)
        }
        return true
    }

    /**
     * The chat's turn when its model is Gemma with the travel adapter on, and
     * the message (or the conversation) names one of the guide's cities, in
     * any language: Roman asked "children's attractions in Kaunas" in Russian
     * in the plain chat and got two places that do not exist, because the
     * plain chat never looked at the venue data. One short call sorts the
     * message: about places -> the venue search on its English version, then
     * the adapter with the cards (answer in the message's language);
     * anything else -> the ordinary chat turn, with its system prompt and history.
     */
    private fun sendTravelFullModel(text: String, history: List<ConversationTurn>, data: ai.localstudio.app.travel.TravelGuideData): Boolean {
        val answerer = travelAnswerer ?: ai.localstudio.app.travel.TravelGuideAnswerer(container, data).also { travelAnswerer = it }
        val match = answerer.cities.find(text) ?: history.asReversed()
            .filter { it.role == Message.ROLE_USER }
            .firstNotNullOfOrNull { answerer.cities.find(it.text) }
            ?: return false
        val startedAt = System.currentTimeMillis()
        generationJob = lifecycleScope.launch {
            val route = withContext(Dispatchers.IO) { runCatching { answerer.route(text, match.city) }.getOrNull() }
            // No answer from the sorting call (Paphos, 20 Dec: "not about places (null)"): search with the question as asked.
            val places = (route ?: ai.localstudio.app.travel.TravelGuideAnswerer.Route.Places(text)) as? ai.localstudio.app.travel.TravelGuideAnswerer.Route.Places
            if (places == null || stoppedByUser) {
                container.appLog.record("TRAVEL_CHAT", "${match.city}: not about places (${route?.javaClass?.simpleName}), ordinary chat turn")
                if (stoppedByUser) {
                    stoppedByUser = false
                    isGenerating = false
                    setBusy(false)
                } else {
                    sendChat(text, history, emptyList(), NodeValue.Empty)
                }
                return@launch
            }
            val topic = answerer.retrieverFor(match.city).offTopic(places.englishQuery, match.city)
            if (topic != null) {
                container.appLog.record("TRAVEL_CHAT", "${match.city}: off-topic question ($topic), ordinary chat turn")
                sendChat(text, history, emptyList(), NodeValue.Empty)
                return@launch
            }
            val retrieved = answerer.retrieverFor(match.city).forPrompt(places.englishQuery, match.city)
            container.appLog.record("TRAVEL_CHAT", "${match.city}: ${text.length} chars, cards ${retrieved.venues.map { it.venue.id }} (full model)")
            runTravelTurn(answerer, retrieved, text, match.city, startedAt)
        }
        return true
    }

    /**
     * Where each place the answer names is, taken from the map data, not the model (so it cannot be made
     * up): its address or area when the card has one, and a link that opens it pinned on the offline map.
     * Empty when the answer names none of them.
     */
    private fun placeLocations(answer: String, retrieved: ai.localstudio.app.travel.TravelRetriever.Result, city: String): String {
        fun fold(t: String) = ai.localstudio.app.travel.CityCatalog.fold(t)
        val text = fold(answer)
        val named = retrieved.venues.map { it.venue }
            .filter { v -> fold(v.name.substringBefore(" (")).let { it.length >= 4 && text.contains(it) } }
            .distinctBy { it.id }
        if (named.isEmpty()) return ""
        fun field(v: ai.localstudio.app.travel.TravelVenue, key: String) = v.card.lineSequence()
            .firstOrNull { it.startsWith("$key: ") }?.substringAfter(": ")?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("UNKNOWN", ignoreCase = true) }
        fun link(label: String, ids: List<String>) =
            "[$label](localai://map?city=" + android.net.Uri.encode(city) + "&ids=" + android.net.Uri.encode(ids.joinToString(",")) + ")"
        val lines = named.map { v ->
            // The city itself ("Doha" for every place) says nothing: only a street or a district is shown.
            // An address that is only the town ("الدوحة", from addr:city) is the city again, and so is an area equal to it.
            val address = field(v, "Address")
            val townOnly = address?.takeIf { a -> !a.contains(',') && a.none { it.isDigit() } && fold(a) == field(v, "Area")?.let { fold(it) } }
            val where = listOfNotNull(address?.takeIf { it != townOnly }, field(v, "Area")).distinct()
                .filterNot { fold(it) == fold(city) || fold(it) == fold(v.city) || (townOnly != null && fold(it) == fold(townOnly)) }
                .joinToString(", ")
            "- " + link("📍 " + v.name.substringBefore(" ("), listOf(v.id)) + if (where.isNotEmpty()) " — $where" else ""
        }
        val all = if (named.size > 1) "\n\n" + link(getString(R.string.travel_chat_all_on_map), named.map { it.id }) else ""
        return "\n\n**" + getString(R.string.travel_chat_where) + "**\n\n" + lines.joinToString("\n") + all
    }

    /** Answers [question] from the [retrieved] venue cards with the travel model, in a new assistant bubble. */
    private fun runTravelTurn(
        answerer: ai.localstudio.app.travel.TravelGuideAnswerer,
        retrieved: ai.localstudio.app.travel.TravelRetriever.Result,
        question: String,
        city: String,
        startedAt: Long,
        model: ai.localstudio.app.models.LocalModelSeed? = null,
    ) {

        generationJob = lifecycleScope.launch {
            adapter.add(Message.assistant(body = "…", details = null).copy(timestamp = startedAt))
            val placeholderIndex = adapter.lastIndex()
            binding.messages.scrollToPosition(placeholderIndex)
            val partial = MutableStateFlow<String?>(null)
            val renderJob = launch {
                var lastRendered: String? = null
                while (isActive) {
                    val shown = partial.value
                    if (!shown.isNullOrBlank() && shown != lastRendered) {
                        adapter.update(placeholderIndex, Message.assistant(body = shown, details = null).copy(timestamp = startedAt))
                        lastRendered = shown
                    }
                    delay(RENDER_INTERVAL_MS)
                }
            }
            GenerationKeepAliveService.begin(this@ChatActivity)
            val result = try {
                withContext(Dispatchers.IO) {
                    runCatching { answerer.answer(retrieved, question, model) { partial.value = it } }
                }
            } finally {
                GenerationKeepAliveService.end(this@ChatActivity)
            }
            renderJob.cancel()
            isGenerating = false
            generationJob = null
            setBusy(false)
            if (stoppedByUser) {
                stoppedByUser = false
                adapter.update(placeholderIndex, Message.error(body = getString(R.string.chat_stopped), details = null))
            } else {
                result
                    .onSuccess { reply ->
                        val body = reply?.let {
                            // The bubble reads Markdown, where one line break joins the lines: each place keeps its own line.
                            ai.localstudio.app.travel.TravelAnswerText.withoutCitations(ai.localstudio.app.travel.TravelAnswerText.clean(it.raw))
                                .replace(Regex(" *\n(?!\n)"), "  \n")
                                .let { text -> text + placeLocations(text, retrieved, city) }
                        }?.ifBlank { null } ?: getString(if (reply == null) R.string.travel_model_missing else R.string.chat_empty_answer)
                        val ms = System.currentTimeMillis() - startedAt
                        container.appLog.record("TRAVEL_CHAT", "done in $ms ms")
                        adapter.update(
                            placeholderIndex,
                            Message.assistant(
                                body = body,
                                details = getString(R.string.travel_chat_details, city, retrieved.venues.size) +
                                    " · " + getString(R.string.chat_detail_duration_ms, ms) +
                                    (reply?.timing?.let { " · $it" } ?: ""),
                            ).copy(timestamp = startedAt),
                        )
                    }
                    .onFailure { error ->
                        val body = when (error) {
                            is OperationTimeoutException -> getString(R.string.chat_timeout_message, error.limitMs / 1000)
                            else -> error.message ?: error.toString()
                        }
                        container.appLog.record("GENERATION_ERROR", "travel chat: ${error.javaClass.simpleName}: $body")
                        adapter.update(placeholderIndex, Message.error(body = body, details = error.javaClass.simpleName))
                    }
            }
            binding.messages.scrollToPosition(adapter.itemCount - 1)
            persist()
        }
    }

    /**
     * Cancelling the coroutine driving generate() is not a no-op gesture:
     * FallbackTextRuntime/LlamaCppRuntime's callbackFlow already tears down
     * on cancellation exactly the way the generation timeout does (native
     * decode stops at the next chunk boundary, nativeCancel() is called from
     * awaitClose) — so this reuses a path that was already made safe rather
     * than adding a second cancellation mechanism. That is what actually lets
     * the user load a different model or switch to cloud right away instead
     * of waiting out a hang.
     */
    private fun stopGeneration() {
        if (!isGenerating) return
        stoppedByUser = true
        generationJob?.cancel()
    }

    private fun setBusy(busy: Boolean) {
        if (!busy && binding.progress.visibility == android.view.View.VISIBLE &&
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        ) {
            GenerationKeepAliveService.answerReady(this)
        }
        binding.progress.visibility = if (busy) android.view.View.VISIBLE else android.view.View.GONE
        // The send button doubles as stop while a turn is in flight, rather
        // than disabling — waiting out a stuck model used to be the only
        // option, which is exactly what made switching to a lighter model or
        // to cloud impossible without force-closing the app.
        binding.sendButton.isEnabled = true
        binding.sendButton.icon = androidx.core.content.ContextCompat.getDrawable(
            this, if (busy) R.drawable.ic_stop else R.drawable.ic_send,
        )
        binding.sendButton.contentDescription = getString(if (busy) R.string.chat_stop else R.string.send)
        // The mic has no "stop the other thing" role generation's own button
        // already covers, so it is disabled outright rather than doubling as
        // anything — see send()'s own guard for why starting a recording
        // during an active generation must not be possible at all, not just
        // discouraged.
        binding.micButton.isEnabled = !busy
    }

    private companion object {
        // Chat-specific only — every navigation item shared with the rest of
        // the app now comes from UtilityMenu, which owns its own ids.
        const val MENU_MEMORY = 1
        const val MENU_HISTORY = 5
        const val MENU_FILES = 6
        const val MENU_SHARE_CHAT = 7
        const val MENU_CLEAR = 8

        // Was temporarily raised to 30 minutes to measure real on-device
        // timing for heavier local models before picking a production value
        // (see git history). That data is in: the smallest local model
        // answers in under a minute, a ~5.5GB model gets a first token in
        // under two minutes, and anything that doesn't fit in RAM fails on
        // load — long before generation would even start — rather than
        // hanging inside this timeout. 5 minutes gives real answers room
        // without leaving the send button disabled for half an hour on an
        // actual hang.
        const val GENERATION_TIMEOUT_MS = 5 * 60 * 1_000L

        /** Hard upper bound, time queued on the device-memory gate included — see withOperationTimeout. */
        const val GENERATION_DEADLINE_MS = 10 * 60 * 1_000L

        // How often a streaming answer's bubble is allowed to re-render —
        // see the renderJob comments in send()/sendCompare(). Fast enough
        // that streaming still reads as continuous, slow enough that it
        // never competes for the main thread with something as latency-
        // sensitive as the Stop button's own click.
        const val RENDER_INTERVAL_MS = 150L

        // Turns, not tokens: the context engine's own budget trims whatever
        // does not fit. This just bounds how much history gets rendered and
        // handed over in the first place.
        const val MAX_HISTORY_TURNS = 12

        // Base64 inflates this by ~1.33x on top; most vision-capable APIs
        // reject requests well below what a modern phone camera produces
        // uncompressed, so this exists to fail fast with a clear message
        // instead of sending a multi-minute upload that the server rejects
        // anyway.
        const val MAX_IMAGE_BYTES = 20L * 1024 * 1024

        // Longest side after downscaling. Generous relative to what a vision
        // model actually reads at — cloud APIs downscale to roughly this
        // range server-side already, and llama.cpp's mtmd encoders (Gemma's
        // included) operate on inputs well under this — while still far
        // below a modern phone camera's native resolution, which is what
        // was turning a single attached photo into a multi-minute vision
        // encode on-device (see llama_jni.cpp's nativeGenerateWithImages).
        const val MAX_IMAGE_DIMENSION = 1280

        const val IMAGE_JPEG_QUALITY = 85

        // Short enough to read as "live", long enough that Tiny is done
        // transcribing everything so far well before the next tick.
        // Matches UtteranceConfig.refreshMs (docs/12-audio.md) — a validated
        // number from a working implementation, not a guess.
        const val PREVIEW_INTERVAL_MS = 2_000L
        const val PREVIEW_FIRST_DELAY_MS = 700L
    }
}
