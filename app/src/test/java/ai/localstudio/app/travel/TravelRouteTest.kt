package ai.localstudio.app.travel

import org.junit.Assert.assertEquals
import org.junit.Test

class TravelRouteTest {
    @Test
    fun generalReplyRoutesToGeneral() {
        assertEquals(TravelGuideAnswerer.Route.General, TravelGuideAnswerer.parseRoute("GENERAL", "Какая доза амлодипина?"))
        assertEquals(TravelGuideAnswerer.Route.General, TravelGuideAnswerer.parseRoute("**GENERAL**\n", "x"))
        assertEquals(TravelGuideAnswerer.Route.General, TravelGuideAnswerer.parseRoute("GENERAL: what is the capital of France?", "x"))
    }

    @Test
    fun placesReplyGivesTheEnglishSearchQuery() {
        assertEquals(
            TravelGuideAnswerer.Route.Places("Is there a zoo in Kaunas?"),
            TravelGuideAnswerer.parseRoute("PLACES: Is there a zoo in Kaunas?\n", "Есть ли в Каунасе зоопарк?"),
        )
    }

    @Test
    fun emptyOrUnexpectedReplySearchesWithTheQuestionAsAsked() {
        assertEquals(TravelGuideAnswerer.Route.Places("zoo?"), TravelGuideAnswerer.parseRoute("", "zoo?"))
        assertEquals(TravelGuideAnswerer.Route.Places("zoo?"), TravelGuideAnswerer.parseRoute("PLACES: " + "a".repeat(200), "zoo?"))
        assertEquals(TravelGuideAnswerer.Route.Places("zoo?"), TravelGuideAnswerer.parseRoute("Sure! Here you go", "zoo?"))
    }

    @Test
    fun promptEndsWithTheQuestion() {
        assert(TravelGuideAnswerer.routePrompt("Где зоопарк?", "Kaunas").endsWith("Где зоопарк? ->"))
    }
}
