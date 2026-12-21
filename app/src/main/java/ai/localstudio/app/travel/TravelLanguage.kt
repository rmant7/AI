package ai.localstudio.app.travel

/**
 * The language a question is written in, as a short code (ru, uk, ar, he, de,
 * es, fr, it, tr, lt, en): picks the translated one-line venue descriptions
 * ([TravelVenue.short]) and the "closest places" header, so a Russian answer
 * is not followed by English lines. Alphabet first, then common words and
 * letters; anything unclear is English (the data's own language).
 */
object TravelLanguage {
    private val WORDS = mapOf(
        "de" to setOf("der", "die", "das", "und", "ist", "ein", "eine", "gibt", "es", "wo", "wann", "kinder", "mit", "für", "nicht", "ich", "was", "kann", "man", "hier", "wie"),
        "es" to setOf("el", "la", "los", "las", "y", "es", "hay", "dónde", "donde", "niños", "para", "qué", "que", "con", "una", "un", "puedo", "cuánto", "aquí"),
        "fr" to setOf("le", "la", "les", "et", "est", "il", "y", "a", "où", "des", "enfants", "pour", "une", "un", "avec", "quel", "quelle", "faire", "ici", "peut"),
        "it" to setOf("il", "lo", "la", "gli", "e", "è", "c'è", "dove", "bambini", "per", "una", "un", "con", "che", "quale", "cosa", "fare", "qui"),
        "tr" to setOf("ve", "bir", "için", "nerede", "çocuk", "çocuklar", "var", "mı", "mi", "ne", "nasıl", "burada"),
        "lt" to setOf("ir", "yra", "kur", "vaikai", "vaikams", "su", "kas", "kada", "čia", "ar"),
        "en" to setOf("the", "is", "are", "there", "what", "where", "kids", "for", "with", "can", "we", "any", "a", "to", "do", "in", "and"),
    )
    private val LETTERS = mapOf(
        "es" to "ñ¿¡", "de" to "ßäöü", "fr" to "çéèàêù", "tr" to "ğşı", "lt" to "ąčęėįšųūž",
    )
    private val WORD = Regex("[\\p{L}']+")

    fun detect(text: String): String {
        if (text.any { it in 'Ѐ'..'ӿ' }) return if (text.any { it in "іїєґІЇЄҐ" }) "uk" else "ru"
        if (text.any { it in '؀'..'ۿ' }) return "ar"
        if (text.any { it in '֐'..'׿' }) return "he"
        val lower = text.lowercase()
        val words = WORD.findAll(lower).map { it.value }.toList()
        val scores = WORDS.mapValues { (_, set) -> words.count { it in set }.toDouble() }.toMutableMap()
        LETTERS.forEach { (lang, letters) -> scores[lang] = (scores[lang] ?: 0.0) + 1.5 * lower.count { it in letters } }
        val best = scores.maxByOrNull { it.value } ?: return "en"
        return if (best.value <= 0.0 || best.value <= (scores["en"] ?: 0.0)) "en" else best.key
    }

    private val CLOSEST = mapOf(
        "ru" to "Похожие места (%s):", "uk" to "Схожі місця (%s):", "ar" to "أماكن قريبة مما تبحث عنه (%s):",
        "he" to "מקומות דומים (%s):", "de" to "Ähnliche Orte (%s):", "es" to "Lugares similares (%s):",
        "fr" to "Lieux similaires (%s) :", "it" to "Luoghi simili (%s):", "tr" to "Benzer yerler (%s):",
        "lt" to "Panašios vietos (%s):",
    )

    /** "In Podgorica, from the city map:", for a city known only from its downloaded map (English for now). */
    fun mapHeader(city: String): String = "In $city, from the city map:"

    /** "Closest places I have in Kaunas:" in [lang]; [city] empty when the places are from several cities. */
    fun closestHeader(lang: String, city: String): String {
        val pattern = CLOSEST[lang] ?: return if (city.isEmpty()) "Closest places I have:" else "Closest places I have in $city:"
        return if (city.isEmpty()) pattern.replace(" (%s)", "") else pattern.format(city)
    }
}
