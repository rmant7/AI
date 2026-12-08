package ai.localstudio.app.travel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [TravelRetriever] must pick the same cards as `retrieve_smart` in the
 * TravelModel repo, which the model was fine-tuned and evaluated on.
 * travel_guide_golden.json holds that Python version's output for every
 * English test question (plus a few casual ones), recorded by
 * scripts/export_android_assets.py together with the asset itself.
 */
class TravelRetrieverTest {

    private val data = TravelGuideData.parse(File("src/main/assets/travel_guide.json").readText())
    private val retriever = TravelRetriever(data)

    private val golden = Json.parseToJsonElement(
        requireNotNull(javaClass.classLoader?.getResource("travel_guide_golden.json")).readText(),
    ).jsonArray.map { it.jsonObject }

    @Test
    fun matchesPythonRetrieveSmart() {
        val failures = golden.mapNotNull { case ->
            val city = case.getValue("city").jsonPrimitive.content
            val q = case.getValue("q").jsonPrimitive.content
            val want = case.getValue("venues").jsonArray.map { it.jsonPrimitive.content }
            val wantDropped = case.getValue("dropped").jsonArray.map { it.jsonPrimitive.content }
            val got = retriever.retrieveSmart(q, city)
            val gotIds = got.venues.map { it.venue.id }
            val gotDropped = got.dropped.map { it.seed }
            if (gotIds == want && gotDropped == wantDropped) null else "$city | $q\n  want $want $wantDropped\n  got  $gotIds $gotDropped"
        }
        assertTrue("${failures.size}/${golden.size} differ:\n" + failures.take(10).joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun knownCityNeverGetsEmptyContext() {
        for (city in data.cities) {
            val res = retriever.retrieveSmart("how do I get a taxi from the airport?", city)
            assertTrue(city, res.venues.isNotEmpty())
        }
    }

    @Test
    fun tokenizerFoldsDiacriticsAndSplitsUnderscores() {
        assertEquals(listOf("park", "playground"), TravelRetriever.tokenize("park_playground"))
        assertEquals(listOf("zoologijos", "sodas"), TravelRetriever.tokenize("Zoologijos sodas"))
        assertEquals(listOf("muzej", "sarajevo"), TravelRetriever.tokenize("Muzéj — Sarajevo"))
    }

    @Test
    fun answerTextStripsThinkBlockAndCitations() {
        val raw = "<think>\n\n</think>\n\nThe zoo opens at 08:30 [colombo/dehiwala-zoo].<|im_end|>"
        val clean = TravelAnswerText.clean(raw)
        assertEquals("The zoo opens at 08:30 [colombo/dehiwala-zoo].", clean)
        assertEquals(listOf("colombo/dehiwala-zoo"), TravelAnswerText.citedIds(clean))
        assertEquals("The zoo opens at 08:30.", TravelAnswerText.withoutCitations(clean))
    }
}
