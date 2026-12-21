package ai.localstudio.app.travel

import org.junit.Assert.assertEquals
import org.junit.Test

class TravelAnswerEnrichTest {
    private fun venue(id: String, name: String, description: String) = TravelVenue(
        id = id, city = "Pristina", category = "park", indoor = false, free = true, status = "verified",
        description = description, card = "[$id] $name | category: park | Pristina", fields = emptyList(),
    )

    private val bears = venue("pristina/bear-sanctuary", "Bear Sanctuary", "Rescued bears in big enclosures. Open daily.")
    private val park = venue("pristina/germia-park", "Germia Park", "Forest park with playgrounds")
    private val byId = mapOf(bears.id to bears, park.id to park)

    @Test
    fun bareListGetsOneVerifiedLinePerPlace() {
        val answer = "In Pristina, my verified list includes: Bear Sanctuary [pristina/bear-sanctuary]; Germia Park [pristina/germia-park]."
        assertEquals(
            "In Pristina, my verified list includes:\n" +
                "• Bear Sanctuary: Rescued bears in big enclosures. [pristina/bear-sanctuary]\n" +
                "• Germia Park: Forest park with playgrounds [pristina/germia-park]",
            TravelAnswerText.enrich(answer, listOf(bears, park), byId::get),
        )
    }

    @Test
    fun noInformationAnswerSuggestsTheRetrievedPlaces() {
        val answer = "I don't have any verified information about Disneyland in Pristina."
        assertEquals(
            "$answer\n\nClosest places I have in Pristina:\n" +
                "• Bear Sanctuary: Rescued bears in big enclosures. [pristina/bear-sanctuary]",
            TravelAnswerText.enrich(answer, listOf(bears), byId::get),
        )
    }

    @Test
    fun otherAnswersAndUnknownIdsAreLeftAlone() {
        val hours = "Opening hours of Bear Sanctuary: 10:00-18:00. [pristina/bear-sanctuary]"
        assertEquals(hours, TravelAnswerText.enrich(hours, listOf(bears), byId::get))
        val unknown = "In Pristina, my verified list includes: Somewhere [pristina/nowhere]."
        assertEquals(unknown, TravelAnswerText.enrich(unknown, listOf(bears), byId::get))
        val noInfoCited = "I don't have verified information about its prices. [pristina/bear-sanctuary]"
        assertEquals(noInfoCited, TravelAnswerText.enrich(noInfoCited, listOf(bears), byId::get))
    }

    @Test
    fun answerInAnotherLanguageThatCitesNothingAlsoGetsTheClosestPlaces() {
        val answer = "Ich habe keine verifizierten Informationen über Disneyland in Pristina."
        assertEquals(
            "$answer\n\nClosest places I have in Pristina:\n" +
                "• Bear Sanctuary: Rescued bears in big enclosures. [pristina/bear-sanctuary]",
            TravelAnswerText.enrich(answer, listOf(bears), byId::get),
        )
    }

    @Test
    fun firstSentenceIsNotCutAtAnInitial() {
        val museum = venue("kaunas/aviation-museum", "Aviation Museum", "Aviation museum at the old S. Darius airfield. Planes.")
        assertEquals("• Aviation Museum: Aviation museum at the old S. Darius airfield. [kaunas/aviation-museum]", TravelAnswerText.placeLine(museum))
    }

    @Test
    fun bareListInAnotherLanguageIsEnrichedToo() {
        val answer = "في بريشتينا، لدي معلومات مؤكدة حول: Bear Sanctuary [pristina/bear-sanctuary]؛ Germia Park [pristina/germia-park]."
        assertEquals(
            "في بريشتينا، لدي معلومات مؤكدة حول:\n" +
                "• Bear Sanctuary: Rescued bears in big enclosures. [pristina/bear-sanctuary]\n" +
                "• Germia Park: Forest park with playgrounds [pristina/germia-park]",
            TravelAnswerText.enrich(answer, listOf(bears, park), byId::get),
        )
    }

    @Test
    fun singlePlaceWithDetailsIsNotAList() {
        val answer = "Opening hours of Bear Sanctuary: 10:00-18:00 [pristina/bear-sanctuary]; also Germia Park: dawn to dusk [pristina/germia-park]"
        assertEquals(answer, TravelAnswerText.enrich(answer, listOf(bears, park), byId::get))
        val one = "You can see bears at Bear Sanctuary [pristina/bear-sanctuary]. It is open daily."
        assertEquals(one, TravelAnswerText.enrich(one, listOf(bears), byId::get))
    }

    @Test
    fun bareListOfOnePlaceGetsItsLineToo() {
        val answer = "في بريشتينا، لدي: Bear Sanctuary [pristina/bear-sanctuary]."
        assertEquals(
            "في بريشتينا، لدي:\n• Bear Sanctuary: Rescued bears in big enclosures. [pristina/bear-sanctuary]",
            TravelAnswerText.enrich(answer, listOf(bears), byId::get),
        )
    }

    @Test
    fun listLinesNamingNoContextPlaceAreDropped() {
        val answer = "In Pristina you could visit:\n" +
            "• Bear Sanctuary: rescued bears [pristina/bear-sanctuary]\n" +
            "• Pristina Aquapark: slides [pristina/aquapark]\n" +
            "• Germia Park, a big forest park\n" +
            "• Dragon Castle, fun for kids\n" +
            "Check hours before you go."
        val checked = TravelAnswerText.dropUnsupported(answer, listOf(bears, park))
        assertEquals(2, checked.dropped)
        assertEquals(
            "In Pristina you could visit:\n" +
                "• Bear Sanctuary: rescued bears [pristina/bear-sanctuary]\n" +
                "• Germia Park, a big forest park\n" +
                "Check hours before you go.",
            checked.text,
        )
    }

    @Test
    fun hyphenatedCityIdsAreCitations() {
        assertEquals(listOf("cluj-napoca/osm-w123"), TravelAnswerText.citedIds("The park [cluj-napoca/osm-w123]."))
    }

    @Test
    fun mapOnlyCityGeneralQuestionGetsNoRefusal() {
        val zoo = TravelVenue(
            id = "podgorica/osm-w1", city = "Podgorica", category = "zoo", indoor = false, free = false, status = "osm",
            description = "Zoo in Podgorica.", card = "[podgorica/osm-w1] City Zoo | category: zoo | Podgorica", fields = emptyList(),
        )
        val refusal = "I don't have verified information about a child attraction in my data, so I can't recommend places there."
        val text = TravelAnswerText.enrich(refusal, listOf(zoo), { null }, "en", general = true)
        org.junit.Assert.assertTrue(text, text.startsWith("In Podgorica, from the city map:\n• City Zoo"))
        org.junit.Assert.assertFalse(text, text.contains("don't have"))
    }
}
