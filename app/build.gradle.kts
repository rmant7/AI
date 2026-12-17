import java.util.Base64

plugins {
    // Both versions are declared here so AGP and the Kotlin Android plugin land
    // in the same classpath — the Kotlin plugin needs AGP's classes to apply.
    id("com.android.application") version "8.7.3"
    // 2.3.21, not 2.1.0 like :core/:openai/:whisper: com.google.mlkit:genai-prompt/
    // genai-common:1.0.0-beta4 ship Kotlin metadata compiled with 2.3.0 — a
    // 2.1.0 compiler can't read it at all ("Module was compiled with an
    // incompatible version of Kotlin", real CI failure, not a guess). Each
    // module declares its own Kotlin plugin version (see this repo's root
    // build.gradle.kts) specifically so a bump like this stays local to the
    // one module that needs it — a newer compiler reading the other modules'
    // 2.1.0-compiled output is the normal, supported direction; only the
    // reverse breaks.
    id("org.jetbrains.kotlin.android") version "2.3.21"
    kotlin("plugin.serialization") version "2.3.21"
}

repositories {
    google()
    mavenCentral()
    // Resolves com.github.rmant7:Mobile_mem0, via :core-chat and
    // :commercial-memory (both depend on it) — Gradle resolves each
    // module's own compileClasspath against its own repositories block, not
    // whatever a project() dependency declared. See MOBILE_MEM0_DEPENDENCY.md.
    maven { url = uri("https://jitpack.io") }
}

// versionName/versionCode are static and near-useless for "is this actually
// the build I was just sent" — every APK this project has ever produced
// carries the same "0.1"/1. The commit this APK was built from is the one
// thing that actually answers that question, so it gets baked in directly
// rather than relying on anyone to remember to bump a version number.
val gitSha: String = runCatching {
    ProcessBuilder("git", "rev-parse", "--short=10", "HEAD")
        .directory(rootDir)
        .redirectErrorStream(true)
        .start()
        .let { process -> process.inputStream.bufferedReader().readText().trim() to process.waitFor() }
        .let { (output, exitCode) -> if (exitCode == 0) output else "unknown" }
}.getOrDefault("unknown")

// Correlates with the "apk-N" GitHub Release tag CI publishes under.
val ciRun: String = System.getenv("GITHUB_RUN_NUMBER") ?: "local"

// Bundled cloud-provider keys: sourced from GitHub Actions secrets
// (<PREFIX>_1, _2, ...) at CI build time, never committed to the repo, baked
// into BuildConfig as a comma-joined list (Base64-encoded — see below) so a
// fresh install has a working cloud fallback with nothing for the user to
// type in. See ai.localstudio.app.keys.BundledApiKeys, which decodes this
// and only ever reaches for one of these once the user's own key pool has
// nothing usable. Locally (no such env vars set) this is just an empty
// string, same as "no bundled keys".
//
// Base64, not the raw joined string: this CI workflow tees the whole build
// log to a file and publishes a grepped excerpt of it to the (public)
// ci-status branch on every run. A raw key is very unlikely to ever reach
// that log, but an unlikely path (a value that broke the generated Kotlin
// string literal and got echoed back in a compiler error, say) is exactly
// the kind of thing worth foreclosing outright rather than trusting not to
// happen — Base64's alphabet can never itself break a Kotlin string
// literal, so there is no such path left for it to happen through.
fun bundledKeys(envPrefix: String): String {
    val joined = (1..5)
        .mapNotNull { System.getenv("${envPrefix}_$it")?.trim()?.takeIf { key -> key.isNotEmpty() } }
        .joinToString(",")
    return Base64.getEncoder().encodeToString(joined.toByteArray(Charsets.UTF_8))
}

val localAiAbis = providers.gradleProperty("localai.abis").orElse("arm64-v8a").get()
    .split(',').map { it.trim() }.filter { it.isNotEmpty() }

android {
    namespace = "ai.localstudio.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "ai.localstudio.app"
        minSdk = 26
        targetSdk = 35
        // The CI run number, so Android's App info shows which build is installed ("0.1.523").
        versionCode = ciRun.toIntOrNull() ?: 1
        versionName = if (ciRun.toIntOrNull() != null) "0.1.$ciRun" else "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "GIT_SHA", "\"$gitSha\"")
        buildConfigField("String", "CI_RUN", "\"$ciRun\"")
        buildConfigField("String", "GROQ_BUNDLED_KEYS", "\"${bundledKeys("GROQ_API_KEY")}\"")
        buildConfigField("String", "GEMINI_BUNDLED_KEYS", "\"${bundledKeys("GEMINI_API_KEY")}\"")
        // The "key" bundled here is GigaChat's OAuth "authorization key"
        // (base64 client_id:client_secret), not a bearer token — see
        // GigaChatTokenProvider for why that distinction matters.
        buildConfigField("String", "GIGACHAT_BUNDLED_KEYS", "\"${bundledKeys("GIGACHAT_API_KEY")}\"")

        ndk {
            // arm64-only by default (gradle.properties: localai.abis) — every
            // phone worth running a model on. x86_64 only for CI's emulator
            // smoke test, which builds its own APK with -Plocalai.abis=x86_64;
            // bundling it here cost every phone install ~10MB of libraries it
            // can never load.
            abiFilters += localAiAbis
        }
        // llama_jni is built by :llama-runtime now, whisper_jni by :whisper: this module has no native code of its own.
    }

    // A fixed debug key, committed on purpose. AGP generates a throwaway
    // debug keystore when none exists, and CI starts from a clean home every
    // run — so consecutive builds were signed with different keys and Android
    // refused to install one over the other ("App not installed"). This key
    // guards nothing; it exists so that build N+1 upgrades build N.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    // libvosk.so specifically — not JNA's own libjnidispatch.so, which stays
    // bundled since it's what makes Native.register() work at all. Real
    // device report: bundling vosk-android's own .so for every install cost
    // ~19.5MB (arm64-v8a + x86_64, both stored uncompressed under minSdk 26)
    // for a feature most installs never touch. VoskNativeLibrary downloads
    // this file on first actual use and points JNA's own jna.library.path
    // at it instead — see that class's own doc comment for why that works.
    packaging {
        jniLibs {
            excludes += "**/libvosk.so"
            // Every native module (app, whisper, the four CPU-variant builds)
            // ships its own copy from the same NDK.
            pickFirsts += "**/libc++_shared.so"
            // Native libraries compressed inside the APK (unpacked once at install). The map library
            // alone is 11 MB raw; compressed, all libraries go from ~36 MB to ~14 MB, and the APK from
            // ~57 MB to ~35 MB, smaller than before the map was added.
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // registry/ holds the legacy :core catalog (catalog.example.json, the
    // registry.ModelCatalog format), packaged as-is so the APK carries exactly
    // the file :core's RepositoryAssetsTest validates. AppContainer.catalog()
    // reads it, but nothing calls that today: the running app takes its model
    // lists from the seed objects (LocalModels, TranslationModels, ...).
    // Not to be confused with model-catalog/local-models.json — the :model-core
    // migration artifact generated from those seeds, deliberately not packaged
    // and not read at runtime (see model-catalog/README.md).
    sourceSets["main"].assets.srcDir(rootProject.file("registry"))
    // The generated :model-core catalogue, for on-device install tests only:
    // packaged into the test APK, never into the app.
    sourceSets["androidTest"].assets.srcDir(rootProject.file("model-catalog"))

    buildTypes {
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
        }
    }
}

// android.kotlinOptions { jvmTarget = "17" } was removed outright by the
// Kotlin 2.3.21 plugin bump above (a hard compile error now, not just a
// deprecation) — this is the replacement DSL, same shape :core's own
// build.gradle.kts already uses.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))
    // The local-AI SDK's API; the app is its first implementation (localai/AppLocalAi).
    implementation(project(":local-ai-sdk"))
    // The unified local-model domain. Phase 2: only LegacyCatalogMapper uses
    // it, and nothing at runtime calls that yet.
    implementation(project(":model-core"))
    // Phase 3b: ModelInstallation (ai.localstudio.app.modelinstall) wires it
    // to Android; no consumer uses it yet.
    implementation(project(":model-install"))
    // NodeExecutors — :core itself no longer depends on :commercial-memory/
    // Mobile_mem0 (see MOBILE_MEM0_DEPENDENCY.md), so this app, which
    // actually wants memory-aware chat, needs both explicitly now instead of
    // getting them transitively through :core's old api(...) declarations.
    implementation(project(":core-chat"))
    implementation(project(":commercial-memory"))
    implementation(project(":openai"))
    implementation(project(":whisper"))
    // The local-model engine: llama.cpp JNI (with its dotprod/i8mm variants), LlamaCppRuntime, RAM measuring.
    implementation(project(":llama-runtime"))
    // CPU-feature variants of whisper_jni (dotprod, i8mm) — packaged next to the baseline, picked at runtime by CpuVariant.
    implementation(project(":whisper-dotprod"))
    implementation(project(":whisper-i8mm"))

    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // TranscribeActivity's folder picker: recursively walks a SAF tree Uri.
    implementation("androidx.documentfile:documentfile:1.0.1")
    // Reads embedded orientation for an attached photo — BitmapFactory
    // ignores it, so downscaling+recompressing without this would rotate
    // sideways every image a phone camera saves as landscape bytes with a
    // rotate tag rather than pre-rotated pixels.
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    // The weekly discovery sweep (DiscoveryWorker): survives reboots, waits for Wi-Fi.
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("com.google.android.material:material:1.12.0")
    // Offline city map: draws a downloaded PMTiles file, no tile server (CityMapActivity). OpenGL, not the Vulkan default, for older phones.
    implementation("org.maplibre.gl:android-sdk-opengl:13.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Text-file / PDF attachment → RAG context.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    // Vosk ASR spike (docs/14-vosk-spike.md): Maven Central only, no local
    // AAR, no custom JNI — a real Kaldi-based streaming recognizer, tried
    // as a candidate for replacing whisper.cpp's re-transcribe-the-buffer
    // approach as the live-mic path, with Whisper kept untouched as the
    // slower/high-quality final pass.
    implementation("com.alphacephei:vosk-android:0.3.75")

    // Renders the assistant's markdown (lists, **bold**, code) as formatted
    // text instead of the raw asterisks and hashes an LLM's output is full of.
    implementation("io.noties.markwon:core:4.6.2")

    // Gemini Nano via AICore (docs/04-runtime.md's own feasibility section):
    // a thin client that talks to the on-device AICore *system service* over
    // IPC — the model weights are AICore's own, shared system-wide, never
    // part of this app's process (see that doc's own findings on why that
    // structurally avoids the RAM contention llama.cpp/whisper.cpp GGUF
    // loads compete in). Google Maven only (declared in this module's own
    // `repositories` block above), no native code of this app's own.
    implementation("com.google.mlkit:genai-prompt:1.0.0-beta4")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}

// JVM unit tests (testDebugUnitTest): the legacy → domain catalogue tests
// read the repository's files directly rather than through Android assets.
// -PupdateCatalogSnapshot=true rewrites model-catalog/local-models.json from
// the current mapping instead of comparing against it.
tasks.withType<Test>().configureEach {
    val catalogSnapshot = rootProject.file("model-catalog/local-models.json")
    val madladLanguages = file("src/main/assets/madlad_languages.json")
    inputs.files(catalogSnapshot, madladLanguages).withPropertyName("catalogFiles")
    systemProperty("localai.catalogSnapshot", catalogSnapshot.absolutePath)
    systemProperty("localai.madladLanguages", madladLanguages.absolutePath)
    val update = providers.gradleProperty("updateCatalogSnapshot").orNull
    inputs.property("updateCatalogSnapshot", update ?: "false")
    if (update != null) systemProperty("localai.updateCatalogSnapshot", update)
}
