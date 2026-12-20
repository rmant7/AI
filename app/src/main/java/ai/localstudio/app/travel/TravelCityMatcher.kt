package ai.localstudio.app.travel

import java.text.Normalizer

/**
 * Finds which of the guide's cities a chat message is about, forgiving the
 * spellings people actually type: "Pristine", "Prishtina", "Colombia",
 * "Pafos", "Sarajewo". A word matches a city (or one of its local spellings)
 * when it is within a small edit distance of it: 1 for names under 6
 * letters, 2 for longer ones ("Kansas" is Kaunas). Words under 4 letters are never compared.
 */
class TravelCityMatcher(cities: List<String>) {

    /** [exact]: the word is the city or a near spelling of it, safe to replace with the city's name; false for a far guess (see [find]). */
    data class Match(val city: String, val word: String, val exact: Boolean = true)

    private val names: List<Pair<String, String>> = cities.flatMap { city ->
        (listOf(city) + ALIASES[city.lowercase()].orEmpty()).map { fold(it) to city }
    }

    /** The first city the text names, with the word as typed, or null. */
    fun find(text: String): Match? {
        for (word in WORD.findAll(text).map { it.value }) {
            val folded = fold(word)
            if (folded.length < 4) continue
            names.firstOrNull { (name, _) -> folded == name }?.let { return Match(it.second, word) }
        }
        for (word in WORD.findAll(text).map { it.value }) {
            val folded = fold(word)
            if (folded.length < 4) continue
            val best = names
                .filter { (name, _) -> name[0] == folded[0] } // "Christina" is not a typo of Pristina
                .map { (name, city) -> Triple(city, name, distance(folded, name)) }
                .filter { (_, name, d) -> d <= if (name.length < 6) 1 else 2 }
                .minByOrNull { it.third }
            if (best != null) return Match(best.first, word)
        }
        // Other alphabets: "в Каунасе", "في كاوناس", "Πάφο" (case endings and attached prefixes, so a stem anywhere in the word).
        for (raw in WORD.findAll(text).map { it.value }) {
            val word = fold(raw)
            STEMS.firstOrNull { (stem, _) -> word.contains(stem) }?.let { (_, city) ->
                if (names.any { it.second == city }) return Match(city, raw)
            }
        }
        // A far typo right after "in", "to", "near"...: "in Kansis" (3 letters off Kaunas). The city is
        // switched, but the word is left as typed, so the model can still say it does not know that place.
        val words = WORD.findAll(text).map { it.value }.toList()
        for (i in 1 until words.size) {
            if (fold(words[i - 1]) !in PREPOSITIONS) continue
            val folded = fold(words[i])
            // Six letters or more: "in Paris" must not become Paphos.
            if (folded.length < 6) continue
            val best = names
                .filter { (name, _) -> name[0] == folded[0] && name.length >= 6 }
                .map { (name, city) -> city to distance(folded, name) }
                .filter { it.second <= 3 }
                .minByOrNull { it.second }
            if (best != null) return Match(best.first, words[i], exact = false)
        }
        return null
    }

    /** [text] with the typed city word replaced by the city's own name, so the model reads "Pristina", not "Pristine". */
    fun normalize(text: String, match: Match): String =
        if (match.word == match.city) text else text.replace(match.word, match.city)

    companion object {
        private val WORD = Regex("[\\p{L}]+")
        private val PREPOSITIONS = setOf("in", "to", "near", "around", "at", "visit", "visiting", "from")

        /** Local and common spellings, lower case. */
        private val ALIASES = mapOf(
            "pristina" to listOf("prishtina", "prishtine", "pristine", "priština", "prishtinë"),
            "paphos" to listOf("pafos"),
            "kaunas" to listOf("kowno", "kovno"),
            "colombo" to listOf("kolomba", "colombia"),
            "sarajevo" to listOf("sarajewo"),
        )

        /** City name stems in other alphabets (folded: lower case, no accents). */
        private val STEMS = listOf(
            "каунас" to "Kaunas", "ковн" to "Kaunas", "كاوناس" to "Kaunas", "κάουνας" to "Kaunas",
            "коломбо" to "Colombo", "كولومبو" to "Colombo", "κολόμπο" to "Colombo",
            "пафос" to "Paphos", "بافوس" to "Paphos", "παφο" to "Paphos",
            "сараев" to "Sarajevo", "سراييفو" to "Sarajevo", "σαράγεβο" to "Sarajevo",
            "приштин" to "Pristina", "بريشتينا" to "Pristina", "πρίστινα" to "Pristina",
        ).map { (stem, city) -> fold(stem) to city }

        /** Lower case, accents dropped: "Priština" -> "pristina". */
        fun fold(s: String): String =
            Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

        fun distance(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val cur = IntArray(b.length + 1)
                cur[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                }
                prev = cur
            }
            return prev[b.length]
        }
    }
}
