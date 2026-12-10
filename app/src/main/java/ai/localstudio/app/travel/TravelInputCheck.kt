package ai.localstudio.app.travel

/**
 * Decides, before the model runs, whether a message is a question the guide
 * can work with. TravelModel was trained only on travel questions, so it
 * never learned to say "I don't understand": a line of random Arabic letters
 * came back as "I don't have verified information about birth dates for War
 * Childhood Museum". Such input gets a plain request to rephrase instead,
 * the way a person would answer, and the model is not run at all.
 */
class TravelInputCheck(data: TravelGuideData) {

    enum class Verdict {
        /** A question to answer. */
        OK,
        /** Hello, thanks, bye: answered with a short greeting and what to ask. */
        GREETING,
        /** No English words at all (another script): ask for English. */
        NOT_ENGLISH,
        /** Mostly words that are neither English nor names from the data. */
        UNCLEAR,
    }

    /** Every word in the venue data (names, areas, categories, descriptions) plus everyday English. */
    private val known: Set<String> = buildSet {
        data.venues.forEach { v ->
            v.fields.forEach { addAll(it) }
            addAll(TravelRetriever.tokenize(v.card))
        }
        data.cities.forEach { addAll(TravelRetriever.tokenize(it)) }
        addAll(COMMON)
        addAll(GREETINGS)
    }

    fun check(text: String): Verdict {
        val words = TravelRetriever.tokenize(text).filter { it.length > 1 || it in setOf("a", "i") }
        if (words.isEmpty() || words.none { w -> w.any { it in 'a'..'z' } }) {
            return if (text.any { it.isLetter() }) Verdict.NOT_ENGLISH else Verdict.UNCLEAR
        }
        val latin = words.filter { w -> w.all { it in 'a'..'z' || it.isDigit() } }
        if (latin.size * 2 < words.size) return Verdict.NOT_ENGLISH
        if (latin.all { it in GREETINGS }) return Verdict.GREETING
        val knownCount = latin.count { it in known || it.all(Char::isDigit) || nearKnown(it) }
        return if (knownCount * 2 >= latin.size) Verdict.OK else Verdict.UNCLEAR
    }

    /** A one-letter typo of a known word ("pllace", "witth", "musem") still counts. */
    private fun nearKnown(word: String): Boolean {
        if (word.length < 4) return false
        return known.any { k -> kotlin.math.abs(k.length - word.length) <= 1 && k[0] == word[0] && TravelCityMatcher.distance(k, word) <= 1 }
    }

    companion object {
        private val GREETINGS = setOf(
            "hi", "hello", "hey", "hiya", "thanks", "thank", "you", "thx", "ok", "okay", "bye", "goodbye",
            "good", "morning", "evening", "afternoon", "night", "there", "all", "everyone", "guys", "cheers", "yo", "sup", "great", "cool", "nice",
        )

        /** Everyday English a travel question is made of, beyond the words in the data. */
        private val COMMON = (
            "a an the is are was were be been being am to of in on at for and or but with without from by about " +
                "what whats which who whom whose where when why how much many more most less least any some all every each " +
                "does do did doing done can could would should will shall may might must need want wants like love " +
                "i im we our us me my mine you your yours he she they them their it its this that these those there here " +
                "tell show give find recommend suggest know think go going get getting take taking bring visit see do " +
                "please kids kid children child childrens family families son daughter baby babies toddler toddlers teen teens " +
                "boy boys girl girls parents mom dad wife husband friends people " +
                "place places thing things something anything everything nothing stuff spot spots activity activities " +
                "good best better great nice fun cool cheap cheapest free expensive popular famous top favourite favorite " +
                "near nearby close around inside outside indoor outdoor city town centre center area day days week weekend " +
                "today tomorrow tonight morning afternoon evening hour hours time times open opening close closed " +
                "price prices cost costs ticket tickets entry entrance fee money pay euro euros dollar dollars " +
                "old age ages year years month months rainy rain sunny hot cold weather summer winter spring autumn " +
                "swim swimming pool pools beach beaches park parks playground playgrounds zoo zoos museum museums animals animal " +
                "play playing games game ride rides walk walking hike bike cycling boat trip trips tour tours " +
                "is isnt dont doesnt cant there theres any yes no not also too very really just only still " +
                "go went way far long walk minutes minute address phone website number call contact book booking " +
                "first last next new other another same different big small little quiet busy safe crowded " +
                "should we our to do with kids what can help info information hello"
            ).split(' ').filter { it.isNotBlank() }.toSet()
    }
}
