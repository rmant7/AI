package ai.localstudio.app.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LoraAdaptersTest {

    private fun seed(id: String, base: String = "gemma-4-e4b-it-q4", scale: Float = 1f) =
        LoraAdapterSeed(id, id, "", setOf(base), "acme/$id", "$id.gguf", 1_000, scale)

    private val travel = seed("travel")
    private val medical = seed("medical", scale = 0.8f)
    private val other = seed("other", base = "qwen")
    private val seeds = listOf(travel, medical, other)
    private val installed = mapOf("travel" to File("/m/travel.gguf"), "medical" to File("/m/medical.gguf"), "other" to File("/m/other.gguf"))

    private fun active(base: String, enabled: Set<String>, have: Map<String, File> = installed) =
        LoraAdapters.active(base, enabled, { it.defaultScale }, { have[it.id] }, seeds)

    @Test
    fun onlySwitchedOnAndDownloadedAdaptersForThisBaseAreApplied() {
        assertEquals(emptyList<Any>(), active("gemma-4-e4b-it-q4", emptySet()))
        assertEquals(listOf("/m/travel.gguf"), active("gemma-4-e4b-it-q4", setOf("travel", "other")).map { it.path.replace('\\', '/') })
        assertEquals(emptyList<Any>(), active("gemma-4-e4b-it-q4", setOf("travel"), have = emptyMap()))
    }

    @Test
    fun severalAdaptersStackInCatalogOrderWithTheirOwnStrength() {
        val result = active("gemma-4-e4b-it-q4", setOf("medical", "travel"))
        assertEquals(listOf("travel", "medical"), result.map { File(it.path).nameWithoutExtension })
        assertEquals(listOf(1f, 0.8f), result.map { it.scale })
    }

    @Test
    fun catalogAdaptersPointAtAKnownBaseModel() {
        val ids = LocalModels.SEEDS.map { it.id }.toSet()
        LoraAdapters.SEEDS.forEach { seed ->
            assertTrue("${seed.id} -> ${seed.baseSeedIds}", seed.baseSeedIds.all { it in ids })
            assertTrue(seed.fileName.endsWith(".gguf"))
        }
        assertEquals(LoraAdapters.SEEDS.size, LoraAdapters.SEEDS.map { it.id }.toSet().size)
    }

    @Test
    fun travelGuideUsesABaseModelOnlyWithItsTravelAdapterOnAndBothDownloaded() {
        val travelOn = travel.copy(travelGuide = true)
        val gemma = LocalModels.SEEDS.first { it.id == "gemma-4-e4b-it-q4" }
        val bases = LocalModels.SEEDS
        fun pick(enabled: Set<String>, adapter: Boolean = true, base: Boolean = true) =
            LoraAdapters.travelGuideBase(bases, enabled, { adapter }, { base && it.id == gemma.id }, listOf(travelOn, medical))
        assertEquals(gemma, pick(setOf("travel")))
        assertEquals(null, pick(emptySet()))
        assertEquals(null, pick(setOf("travel"), adapter = false))
        assertEquals(null, pick(setOf("travel"), base = false))
        assertEquals(null, pick(setOf("medical")))
    }
}
