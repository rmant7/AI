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
}
