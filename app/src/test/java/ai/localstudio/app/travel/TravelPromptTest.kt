package ai.localstudio.app.travel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What the phone sends the model (or answers without it): [TravelRetriever.forPrompt], [TravelRetriever.offTopic], [TravelTiming]. */
class TravelPromptTest {

    private val retriever = TravelRetriever(TravelGuideData.parse(File("src/main/assets/travel_guide.json").readText()))

    @Test
    fun foodHotelsAndTransportGetTheFixedNote() {
        assertEquals("restaurants or places to eat", retriever.offTopic("Best cheap places to eat in Sarajevo?", "Sarajevo"))
        assertEquals("restaurants or places to eat", retriever.offTopic("Where can we have lunch?", "Paphos"))
        assertEquals("hotels or places to stay", retriever.offTopic("Good hotels for families?", "Kaunas"))
    }

    @Test
    fun aNamedVenueStaysWithTheModel() {
        assertNull(retriever.offTopic("restaurant or cafe at CurioCity", "Kaunas"))
        assertNull(retriever.offTopic("can we bring food to the Lithuanian zoo", "Kaunas"))
        assertNull(retriever.offTopic("Is there a zoo?", "Colombo"))
        assertNull(retriever.offTopic("park with monkey bars", "Pristina"))
    }

    @Test
    fun theSecondZooOfTheSameKindIsAddedAfterTheAnswer() {
        val res = retriever.forPrompt("What time does the zoo open?", "Kaunas")
        assertTrue(res.formatContext().contains("Opening hours:"))
        assertTrue(!res.formatContext().contains("Prices:"))
        val also = res.alsoFor("Opening hours of ZOOPARK.LT Kaunas: 10:00-20:00. [kaunas/zoopark-mega]")
        assertTrue(also, also.startsWith("Also Lithuanian Zoo") && also.endsWith("[kaunas/lithuanian-zoo]"))
        assertEquals("", retriever.forPrompt("Is there a zoo?", "Kaunas").alsoFor("x [kaunas/lithuanian-zoo]"))
    }

    @Test
    fun listsGetShortCards() {
        val full = retriever.retrieveSmart("Which museums are good for children?", "Kaunas")
        val short = retriever.forPrompt("Which museums are good for children?", "Kaunas")
        assertTrue(short.compact)
        assertEquals(full.venues.map { it.venue.id }, short.venues.map { it.venue.id })
        assertTrue(short.formatContext().length < full.formatContext().length / 2)
    }

    @Test
    fun aNamedVenueGetsOnlyItsCard() {
        val res = retriever.forPrompt("How much is the ticket for the cable car?", "Sarajevo")
        assertEquals(listOf("sarajevo/cable-car"), res.venues.map { it.venue.id })
    }

    @Test
    fun timingLine() {
        val log = """
            [x] LOCAL_LOAD: model.gguf: starting (ctx=2048, threads=4, weights mapped)
            [x] LOCAL_LOAD: model.gguf: ready in 9876ms (free RAM: 2000 MB)
            [x] LOCAL_GENERATE: m: prompt 412 tok (0 reused from the last turn), prefill 412 tok in 14200ms (29.0 tok/s); generated 31 tok in 3900ms (7.9 tok/s)
        """.trimIndent()
        assertEquals("model load 9.9 s · read 412 tokens 14.2 s · wrote 31 tokens 3.9 s · 4 threads", TravelTiming.summary(log))
        assertNull(TravelTiming.summary("nothing here"))
    }
}
