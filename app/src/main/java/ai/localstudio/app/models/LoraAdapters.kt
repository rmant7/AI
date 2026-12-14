package ai.localstudio.app.models

import ai.localstudio.core.registry.LoraAdapterFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * A LoRA adapter the app offers: a small llama.cpp GGUF LoRA file
 * (convert_lora_to_gguf.py) that changes how one base model answers,
 * applied on top of the base model's own weights when it loads. The base
 * model is downloaded and kept as it is; one base can carry several
 * adapters, each switched on and off on its own (see [LoraAdapters.active]).
 */
data class LoraAdapterSeed(
    val id: String,
    val title: String,
    /** What it changes, one or two sentences. */
    val description: String,
    /** [LocalModelSeed.id]s this adapter was made for; it is refused by llama.cpp on any other model. */
    val baseSeedIds: Set<String>,
    val repoId: String,
    val fileName: String,
    val approxSizeBytes: Long,
    /** Strength it starts at when switched on (1.0 = as trained). */
    val defaultScale: Float = 1f,
    /**
     * Trained on the Travel guide's venue cards and prompt: when it is
     * downloaded and switched on, and its base model is downloaded, the
     * Travel guide answers with that base model + this adapter instead of
     * the small TravelModel.
     */
    val travelGuide: Boolean = false,
)

object LoraAdapters {

    val SEEDS = listOf(
        LoraAdapterSeed(
            id = "gemma4-e4b-travel-v3",
            title = "Travel guide + health answers (any language)",
            description = "Children's attractions in Colombo, Kaunas, Paphos, Sarajevo and Pristina from the verified " +
                "cheaptrip.guru data, plus practical health and medication answers without the " +
                "\"I can't give medical advice\" refusal. Answers in the language of the question.",
            baseSeedIds = setOf("gemma-4-e4b-it-q4"),
            repoId = "omarhatem33/TravelModel-Gemma4-E4B-GGUF",
            fileName = "gemma4-e4b-travel-v3-lora-f16.gguf",
            approxSizeBytes = 209_324_800,
            travelGuide = true,
        ),
    )

    fun byId(id: String): LoraAdapterSeed? = SEEDS.firstOrNull { it.id == id }

    /**
     * The base model the Travel guide should answer with: the first one in
     * [bases] (catalog order) that is downloaded ([baseInstalled]) and has a
     * Travel guide adapter switched on and downloaded. Null: use TravelModel.
     */
    fun travelGuideBase(
        bases: List<LocalModelSeed>,
        enabledIds: Set<String>,
        adapterInstalled: (LoraAdapterSeed) -> Boolean,
        baseInstalled: (LocalModelSeed) -> Boolean,
        seeds: List<LoraAdapterSeed> = SEEDS,
    ): LocalModelSeed? {
        val ready = seeds.filter { it.travelGuide && it.id in enabledIds && adapterInstalled(it) }
        return bases.firstOrNull { base -> baseInstalled(base) && ready.any { base.id in it.baseSeedIds } }
    }

    /** Adapters made for [baseSeedId]. */
    fun forBase(baseSeedId: String, seeds: List<LoraAdapterSeed> = SEEDS): List<LoraAdapterSeed> =
        seeds.filter { baseSeedId in it.baseSeedIds }

    /**
     * What a load of [baseSeedId] applies: the adapters made for it that are
     * switched on ([enabledIds]) and downloaded ([installedFile] non-null),
     * in catalog order, each at its strength from [scaleOf].
     */
    fun active(
        baseSeedId: String,
        enabledIds: Set<String>,
        scaleOf: (LoraAdapterSeed) -> Float,
        installedFile: (LoraAdapterSeed) -> File?,
        seeds: List<LoraAdapterSeed> = SEEDS,
    ): List<LoraAdapterFile> =
        forBase(baseSeedId, seeds)
            .filter { it.id in enabledIds }
            .mapNotNull { seed -> installedFile(seed)?.let { LoraAdapterFile(it.absolutePath, scaleOf(seed).coerceIn(0f, 2f)) } }
}

/** Where downloaded adapters live: models/lora/<id>.gguf next to the models. */
class LoraStore(private val modelsDir: File) {
    fun directory(): File = File(modelsDir, "lora").apply { mkdirs() }
    fun fileFor(seed: LoraAdapterSeed): File = File(directory(), "${seed.id}.gguf")
    fun partFor(seed: LoraAdapterSeed): File = File(directory(), "${seed.id}.gguf.part")
    fun isInstalled(seed: LoraAdapterSeed): Boolean = fileFor(seed).let { it.isFile && it.length() > 0 }
    fun installedFile(seed: LoraAdapterSeed): File? = fileFor(seed).takeIf { isInstalled(seed) }
    fun delete(seed: LoraAdapterSeed) {
        fileFor(seed).delete()
        partFor(seed).delete()
    }
}

sealed interface LoraDownloadState {
    data class Running(val progress: DownloadProgress) : LoraDownloadState
    data class Failed(val message: String) : LoraDownloadState
}

/**
 * Downloads adapters in the app's own scope (an adapter is ~140 MB: minutes,
 * not hours, so no foreground service), resumable through [ModelDownloader]'s
 * .part file. [states] holds only what is running or failed; a finished
 * download is simply installed in [store].
 */
class LoraDownloads(
    private val store: LoraStore,
    private val log: (String) -> Unit,
    private val onInstalled: (LoraAdapterSeed) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Pair<Job, ModelDownloader>>()
    private val _states = MutableStateFlow<Map<String, LoraDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, LoraDownloadState>> = _states

    @Synchronized
    fun start(seed: LoraAdapterSeed) {
        if (jobs.containsKey(seed.id) || store.isInstalled(seed)) return
        val downloader = ModelDownloader()
        _states.update { it + (seed.id to LoraDownloadState.Running(DownloadProgress(store.partFor(seed).length(), seed.approxSizeBytes))) }
        val job = scope.launch {
            val result = runCatching {
                val (_, file) = HuggingFaceResolver.resolveExact(listOf(seed.repoId), seed.fileName)
                    ?: error("${seed.fileName} not found in ${seed.repoId}")
                log("LORA ${seed.id}: downloading ${file.downloadUrl} (${file.sizeBytes / 1_000_000} MB)")
                downloader.download(file.downloadUrl, store.fileFor(seed), store.partFor(seed)) { progress ->
                    _states.update { it + (seed.id to LoraDownloadState.Running(progress)) }
                }
                val got = store.fileFor(seed).length()
                if (file.sizeBytes > 0 && got != file.sizeBytes) {
                    store.delete(seed)
                    error("downloaded $got bytes, expected ${file.sizeBytes}")
                }
            }
            synchronized(this@LoraDownloads) { jobs.remove(seed.id) }
            result.onSuccess {
                _states.update { it - seed.id }
                log("LORA ${seed.id}: installed")
                onInstalled(seed)
            }.onFailure { e ->
                val message = e.message ?: e.javaClass.simpleName
                _states.update { it + (seed.id to LoraDownloadState.Failed(message)) }
                log("LORA ${seed.id}: download FAILED: $message")
            }
        }
        jobs[seed.id] = job to downloader
    }

    @Synchronized
    fun cancel(seed: LoraAdapterSeed) {
        jobs.remove(seed.id)?.let { (job, downloader) ->
            downloader.cancel()
            job.cancel()
        }
        store.partFor(seed).delete()
        _states.update { it - seed.id }
    }

    fun clearFailure(seed: LoraAdapterSeed) = _states.update { if (it[seed.id] is LoraDownloadState.Failed) it - seed.id else it }
}
