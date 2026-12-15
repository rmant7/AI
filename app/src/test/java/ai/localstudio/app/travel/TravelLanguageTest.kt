package ai.localstudio.app.travel

import org.junit.Assert.assertEquals
import org.junit.Test

class TravelLanguageTest {
    @Test
    fun detectsTheQuestionLanguage() {
        assertEquals("ru", TravelLanguage.detect("Какие детские аттракционы есть в Каунасе?"))
        assertEquals("uk", TravelLanguage.detect("Які є атракціони для дітей у Каунасі?"))
        assertEquals("ar", TravelLanguage.detect("هل يوجد حديقة حيوان في كاوناس؟"))
        assertEquals("de", TravelLanguage.detect("Gibt es hier ein Disneyland?"))
        assertEquals("es", TravelLanguage.detect("¿Dónde pueden jugar los niños?"))
        assertEquals("fr", TravelLanguage.detect("Où est le parc aquatique ?"))
        assertEquals("it", TravelLanguage.detect("Dove possono giocare i bambini?"))
        assertEquals("en", TravelLanguage.detect("is there a zoo in Kaunas?"))
        assertEquals("en", TravelLanguage.detect("Kaunas zoo"))
    }

    @Test
    fun headerFollowsTheLanguage() {
        assertEquals("Похожие места (Kaunas):", TravelLanguage.closestHeader("ru", "Kaunas"))
        assertEquals("Closest places I have in Kaunas:", TravelLanguage.closestHeader("en", "Kaunas"))
        assertEquals("Closest places I have in Kaunas:", TravelLanguage.closestHeader("xx", "Kaunas"))
        assertEquals("Ähnliche Orte:", TravelLanguage.closestHeader("de", ""))
    }

    @Test
    fun placeLineUsesTheTranslatedSentenceWhenThereIsOne() {
        val zoo = TravelVenue(
            id = "kaunas/zoo", city = "Kaunas", category = "zoo", indoor = false, free = false, status = "verified",
            description = "National zoo in Oak Park. Open daily.", card = "[kaunas/zoo] Lithuanian Zoo | category: zoo | Kaunas",
            fields = emptyList(), short = mapOf("ru" to "Национальный зоопарк в Дубовом парке."),
        )
        assertEquals("• Lithuanian Zoo: Национальный зоопарк в Дубовом парке. [kaunas/zoo]", TravelAnswerText.placeLine(zoo, "ru"))
        assertEquals("• Lithuanian Zoo: National zoo in Oak Park. [kaunas/zoo]", TravelAnswerText.placeLine(zoo, "de"))
    }
}
