package ai.localstudio.app.travel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TravelCityMatcherTest {
    private val matcher = TravelCityMatcher(listOf("Colombo", "Kaunas", "Paphos", "Pristina", "Sarajevo"))

    private fun city(text: String) = matcher.find(text)?.city

    @Test
    fun exactNames() {
        assertEquals("Colombo", city("Is there a zoo in Colombo?"))
        assertEquals("Sarajevo", city("sarajevo museums for kids"))
    }

    @Test
    fun typosAndLocalSpellings() {
        assertEquals("Pristina", city("What can we do in Pristine with kids?"))
        assertEquals("Pristina", city("Prishtinë parks"))
        assertEquals("Colombo", city("zoo in Colombia"))
        assertEquals("Paphos", city("Pafos beaches"))
        assertEquals("Kaunas", city("Kaunass museum"))
        assertEquals("Kaunas", city("What to visit in Kansas"))
        assertEquals("Kaunas", city("What to visit in Kansis"))
        assertNull(city("What to visit in Paris"))
        assertEquals("Sarajevo", city("Sarajeva cable car"))
    }

    @Test
    fun noCity() {
        assertNull(city("What can you make?"))
        assertNull(city("hello"))
        assertNull(city("Is it open on Sunday?"))
    }

    @Test
    fun normalizeReplacesTheTypedWord() {
        val m = matcher.find("Parks in Pristine?")!!
        assertEquals("Parks in Pristina?", matcher.normalize("Parks in Pristine?", m))
    }

    @Test
    fun displayCutsHalfWrittenCitations() {
        assertEquals("The zoo opens at 08:30.", TravelAnswerText.forDisplay("The zoo opens at 08:30 [colombo/dehiwala-zoo]."))
        assertEquals("The zoo opens at", TravelAnswerText.forDisplay("The zoo opens at [colombo/dehi"))
        assertEquals("", TravelAnswerText.forDisplay("<think>\n"))
    }

    @Test
    fun findsCitiesWrittenInOtherAlphabets() {
        assertEquals("Kaunas", matcher.find("Какие детские аттракционы есть в Каунасе?")!!.city)
        assertEquals("Pristina", matcher.find("Что посмотреть с детьми в Приштине?")!!.city)
        assertEquals("Colombo", matcher.find("ما هي الأماكن المناسبة للأطفال في كولومبو؟")!!.city)
        assertEquals("Sarajevo", matcher.find("Зоопарк в Сараево")!!.city)
        assertEquals("Paphos", matcher.find("Аквапарк в Пафосе")!!.city)
        assertEquals(null, matcher.find("Какие побочные эффекты у амлодипина?"))
    }
}
