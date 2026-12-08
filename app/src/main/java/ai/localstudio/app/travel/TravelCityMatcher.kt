package ai.localstudio.app.travel

import java.text.Normalizer

/**
 * Finds which of the guide's cities a chat message is about, forgiving the
 * spellings people actually type: "Pristine", "Prishtina", "Colombia",
 * "Pafos", "Sarajewo". A word matches a city (or one of its local spellings)
 * when it is within a small edit distance of it: 1 for names up to 6
 * letters, 2 for longer ones. Words under 4 letters are never compared.
 */
class TravelCityMatcher(cities: List<String>) {

    data class Match(val city: String, val word: String)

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
                .filter { (_, name, d) -> d <= if (name.length <= 6) 1 else 2 }
                .minByOrNull { it.third }
            if (best != null) return Match(best.first, word)
        }
        return null
    }

    /** [text] with the typed city word replaced by the city's own name, so the model reads "Pristina", not "Pristine". */
    fun normalize(text: String, match: Match): String =
        if (match.word == match.city) text else text.replace(match.word, match.city)

    companion object {
        private val WORD = Regex("[\\p{L}]+")

        /** Local and common spellings, lower case. */
        private val ALIASES = mapOf(
            "pristina" to listOf("prishtina", "prishtine", "pristine", "priština", "prishtinë"),
            "paphos" to listOf("pafos"),
            "kaunas" to listOf("kowno", "kovno"),
            "colombo" to listOf("kolomba", "colombia"),
            "sarajevo" to listOf("sarajewo"),
        )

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
