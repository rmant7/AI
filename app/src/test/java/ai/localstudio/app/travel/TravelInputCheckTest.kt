package ai.localstudio.app.travel

import ai.localstudio.app.travel.TravelInputCheck.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class TravelInputCheckTest {

    private val check = TravelInputCheck(TravelGuideData.parse(File("src/main/assets/travel_guide.json").readText()))

    @Test
    fun randomLettersAreNotAnswered() {
        // Real phone report: these got "I don't have verified information about birth dates for War Childhood Museum".
        assertEquals(Verdict.NOT_ENGLISH, check.check("ابتثجحخدذرزس"))
        assertEquals(Verdict.UNCLEAR, check.check("asdf qwer zxcv"))
        assertEquals(Verdict.UNCLEAR, check.check("Wobaiay"))
    }

    @Test
    fun greetings() {
        assertEquals(Verdict.GREETING, check.check("hi"))
        assertEquals(Verdict.GREETING, check.check("thank you"))
        assertEquals(Verdict.GREETING, check.check("hello there"))
    }

    @Test
    fun realQuestionsPassEvenWithTypos() {
        listOf(
            "Is there a zoo?",
            "any pllace witth animals near Kaunas",
            "Where can I take my Children in Sarajevo",
            "free attrcations pristina",
            "were do i levae the car at gangaramaya temple",
            "is Lionel Wendt packed in summer",
            "how much is the ticket for the cable car",
        ).forEach { assertEquals(it, Verdict.OK, check.check(it)) }
    }
}
