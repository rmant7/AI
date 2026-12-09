package ai.localstudio.app.travel

/**
 * Where one answer's time went, from the lines LlamaCppRuntime writes to the
 * app log during it ("ready in 9876ms", "prompt 412 tok ... prefill 412 tok
 * in 14200ms ...; generated 31 tok in 3900ms ..."), as one readable line:
 * "model load 9.9 s · read 412 tokens 14.2 s · wrote 31 tokens 3.9 s · 4 threads".
 */
object TravelTiming {
    private val LOADED = Regex("LOCAL_LOAD: .*?: ready in (\\d+)ms")
    private val THREADS = Regex("threads=(\\d+)")
    private val STATS = Regex("prompt (\\d+) tok .*?prefill (\\d+) tok in (\\d+)ms.*?generated (\\d+) tok in (\\d+)ms")

    /** Null when [log] (the part written during the answer) has no turn stats. */
    fun summary(log: String): String? {
        val stats = STATS.findAll(log).lastOrNull()?.groupValues ?: return null
        fun s(ms: String) = String.format(java.util.Locale.ROOT, "%.1f s", ms.toLong() / 1000.0)
        val parts = ArrayList<String>()
        LOADED.findAll(log).lastOrNull()?.let { parts += "model load " + s(it.groupValues[1]) }
        parts += "read ${stats[2]} tokens " + s(stats[3])
        parts += "wrote ${stats[4]} tokens " + s(stats[5])
        THREADS.findAll(log).lastOrNull()?.let { parts += "${it.groupValues[1]} threads" }
        return parts.joinToString(" · ")
    }
}
