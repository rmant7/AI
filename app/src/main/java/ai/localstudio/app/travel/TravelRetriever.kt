package ai.localstudio.app.travel

import java.text.Normalizer
import kotlin.math.ln

/**
 * Picks the venue cards a question needs, for [TravelGuideData]. A straight
 * port of `retrieve_smart` from the TravelModel repo (scripts/retrieve.py):
 * the model was fine-tuned and evaluated on exactly that context, so the
 * ranking here has to match it, not just be "similar".
 *
 * Android's bundled SQLite often has no FTS5, so FTS5's `bm25()` is
 * re-implemented over pre-tokenized fields ([Bm25]). TravelRetrieverTest
 * checks this class against outputs recorded from the Python version.
 *
 * Pure Kotlin, no Android types: runs in a plain JVM unit test.
 */
class TravelRetriever(private val data: TravelGuideData) {

    data class Hit(val venue: TravelVenue, val score: Double)

    /** [compact]: list answers only need each venue's name and kind, so the cards are cut to a few lines (see [forPrompt]). */
    data class Result(
        val venues: List<Hit>,
        val dropped: List<DroppedSeed>,
        val compact: Boolean = false,
        val keepPrices: Boolean = false,
        /** Non-empty: the cards keep only these lines after the header (the field a question about one venue asks for). */
        val fieldLines: List<String> = emptyList(),
    ) {
        /** The text that goes after "Context:" in the prompt. */
        fun formatContext(): String {
            val parts = venues.map {
                when {
                    compact -> compactCard(it.venue.card, keepPrices)
                    fieldLines.isNotEmpty() -> keepLines(it.venue.card, fieldLines)
                    else -> it.venue.card
                }
            } +
                dropped.map { "[checked-and-dropped] ${it.seed} | status: ${it.status} | ${it.reason}" }
            return if (parts.isEmpty()) NO_MATCH else parts.joinToString("\n\n")
        }

        /**
         * The model names one place even when the context has two of the same kind (Kaunas has two zoos,
         * and "What time does the zoo open?" got only ZOOPARK.LT). For a field question: the asked lines
         * of each place of that kind [answer] does not cite, to add after it; "" when there are none.
         */
        fun alsoFor(answer: String): String {
            if (fieldLines.isEmpty() || venues.size < 2) return ""
            val cited = venues.filter { answer.contains(it.venue.id) }
            if (cited.isEmpty()) return ""
            val kinds = cited.map { it.venue.category }.toSet()
            return venues.filter { it.venue.category in kinds && it !in cited }.mapNotNull { hit ->
                val lines = hit.venue.card.split('\n')
                val asked = lines.drop(1).filter { line ->
                    fieldLines.any { line.startsWith(it) } && !line.startsWith("About:") && !line.startsWith("Also called:")
                }
                val name = lines.first().substringAfter("] ").substringBefore(" | ")
                if (asked.isEmpty()) null else "Also $name: " + asked.joinToString("; ") + " [${hit.venue.id}]"
            }.joinToString("\n\n")
        }
    }

    private val venueDocs = data.venues.map { it.fields }
    private val droppedDocs = data.dropped.map { listOf(it.tokens) }

    /** Plain keyword search (Python `retrieve`): top [k] venues by bm25, plus up to 2 dropped seeds. */
    fun retrieve(question: String, city: String?, k: Int = 3): Result {
        val terms = queryTerms(question)
        if (terms.isEmpty()) return Result(emptyList(), emptyList())
        val venues = Bm25.search(venueDocs, VENUE_WEIGHTS, terms).entries
            .filter { city == null || data.venues[it.key].city.equals(city, ignoreCase = true) }
            .sortedWith(compareBy<Map.Entry<Int, Double>> { it.value }.thenBy { it.key })
            .take(k)
            .map { Hit(data.venues[it.key], it.value) }
        val dropped = Bm25.search(droppedDocs, DROPPED_WEIGHTS, terms).entries
            .filter { city == null || data.dropped[it.key].city.equals(city, ignoreCase = true) }
            .sortedWith(compareBy<Map.Entry<Int, Double>> { it.value }.thenBy { it.key })
            .take(2)
            .map { data.dropped[it.key] }
        return Result(venues, dropped)
    }

    /**
     * Category-aware retrieval (Python `retrieve_smart`): "which museums",
     * "where can kids swim", "rainy day" also pull every venue of that kind
     * in the city, so list questions see all candidates; general "what can
     * we do" questions get one venue per kind; a known city never gets an
     * empty context (the model learned that empty means "unknown city").
     */
    fun retrieveSmart(question: String, city: String?, k: Int = 3, kList: Int = 5, kMax: Int = 6): Result {
        val lower = question.lowercase()
        val intents = INTENTS.filter { it.pattern.containsMatchIn(lower) }
        if (intents.isEmpty()) {
            val res = retrieve(question, city, k)
            val strong = res.venues.isNotEmpty() && res.venues[0].score < -5
            return when {
                city != null && !strong && GENERAL.containsMatchIn(lower) -> res.copy(venues = generalPicks(city, 5))
                city != null && res.venues.isEmpty() -> res.copy(venues = generalPicks(city, 3))
                else -> res
            }
        }
        // Name-like words left after removing intent and city words.
        var rest = lower
        for (intent in INTENTS) rest = intent.pattern.replace(rest, " ")
        rest = WORD.findAll(rest).map { it.value }.filter { it !in CITY_WORDS }.joinToString(" ")
        val named = retrieve(rest, city, 2)
        if (named.venues.isNotEmpty() && named.venues[0].score < -10) {
            // The question clearly names a venue: answer about that venue.
            return retrieve(question, city, k)
        }
        val ofKind = data.venues
            .filter { v -> v.status != OUTSIDE_CITY && v.category !in SERVICE_KINDS && intents.any { it.matches(v) } }
            .filter { city == null || it.city.equals(city, ignoreCase = true) }
            // Our checked places first, then the map's best known ones (see [osmRank]).
            .sortedWith(compareBy<TravelVenue> { if (it.status == OSM) 1 else 0 }.thenBy { if (it.status == OSM) -osmRank(it) else 0 }.thenBy { it.id })
            .map { Hit(it, 0.0) }
        if (city != null && ofKind.isEmpty() && named.venues.none { it.score < -5 }) {
            // Nothing of that kind here: a few city cards, so the model says there is no verified venue of that kind.
            return Result(generalPicks(city, 3), named.dropped)
        }
        val seen = HashSet<String>()
        val venues = ArrayList<Hit>()
        for (hit in named.venues.filter { it.score < -5 } + ofKind.take(kList) + named.venues) {
            if (venues.size < kMax && seen.add(hit.venue.id)) venues += hit
        }
        return Result(venues, named.dropped)
    }

    /**
     * [retrieveSmart], trimmed for a phone. The prompt is read by the CPU
     * before the first word comes out (~1,000 tokens for a list on a
     * Snapdragon 685 is most of the wait), so:
     * - a question that clearly names one venue gets that venue's card only
     *   (measured on the 192 casual test questions: 91% content-correct vs
     *   89% with three cards);
     * - a list or "what can we do" answer (4+ venues) gets short cards:
     *   header, About, Ages, Indoor (plus Prices for "free"/"cheap" questions),
     *   about half the text, the same lists in that test.
     */
    fun forPrompt(question: String, city: String?): Result {
        val res = retrieveSmart(question, city)
        return when {
            res.venues.size > 3 -> res.copy(compact = true, keepPrices = PRICE_WORDS.containsMatchIn(question.lowercase()))
            res.venues.size > 1 && res.venues[0].score < -10 -> withField(res.copy(venues = res.venues.take(1)), question)
            // 1 to 3 places (one named, or "the zoo" in a city with two): only the asked field of each.
            // On the 192 test questions this kept the same scores as full cards, 10% fewer prompt tokens.
            else -> withField(res, question)
        }
    }


    /** One venue and a question about one of its fields (price, hours, address...): only that field's lines, plus About. */
    private fun withField(res: Result, question: String): Result {
        val lower = question.lowercase()
        val asked = FIELDS.filter { it.first.containsMatchIn(lower) }.flatMap { it.second }
        return if (asked.isEmpty()) res else res.copy(fieldLines = asked + FIELD_ALWAYS)
    }

    /**
     * What the question asks for when it is a kind of place the data has
     * none of (restaurants, hotels, transport...) and it names no venue:
     * "Best cheap places to eat in Sarajevo?" went through the "cheap" list
     * and came back with a bobsleigh track and a park. Such a question is
     * answered with a fixed note instead, without the model. Null otherwise.
     */
    fun offTopic(question: String, city: String?): String? {
        val lower = question.lowercase()
        val (topic, _, kinds) = OFF_TOPICS.firstOrNull { it.second.containsMatchIn(lower) } ?: return null
        // The downloaded map has such places (restaurants, cafes, pharmacies): the search finds them instead.
        if (data.venues.any { it.status == OSM && it.category in kinds && (city == null || it.city.equals(city, ignoreCase = true)) }) return null
        // A venue named next to the off-topic word ("cafe at CurioCity") is the model's to answer.
        val rest = WORD.findAll(lower).map { it.value }.filter { it !in CITY_WORDS }.joinToString(" ")
        val named = retrieve(rest, city, 1).venues.firstOrNull()
        return topic.takeIf { named == null || named.score > NAMED_VENUE_SCORE }
    }

    /**
     * One venue per kind, verified first: for "what can we do in X" questions.
     * With the city's map downloaded, the map's best known sights follow
     * (Roman asked "what to visit in Paphos" and got karting, an escape room
     * and bowling, while the map had the Tombs of the Kings and four museums).
     */
    fun generalPicks(city: String, n: Int): List<Hit> {
        val out = ArrayList<Hit>()
        val kinds = HashSet<String>()
        val rows = data.venues
            .filter { it.city.equals(city, ignoreCase = true) && it.status != OUTSIDE_CITY && it.status != OSM }
            .sortedWith(compareBy<TravelVenue> { if (it.status == "verified") 0 else 1 }.thenBy { it.id })
        for (v in rows) {
            if (v.category !in kinds && v.category !in GENERAL_SKIP) {
                kinds += v.category
                out += Hit(v, 0.0)
            }
            if (out.size == n) break
        }
        // A city known only from its downloaded map (Podgorica): the map's places for families, one per kind.
        if (out.isEmpty()) return osmKidPicks(city, n + OSM_SIGHTS)
        return out + osmSights(city, OSM_SIGHTS)
    }

    /** Whether [question] asks in general what to do or see ("What can we do with kids?"), not for one thing. */
    fun isGeneral(question: String): Boolean = GENERAL.containsMatchIn(question.lowercase())

    /**
     * The map's places a family would go to, best known first, one per kind in [KID_ORDER] before a
     * second of any kind: a zoo, a water park, a playground, a museum... then the best known sights.
     */
    fun osmKidPicks(city: String, n: Int): List<Hit> {
        val here = data.venues.filter { it.status == OSM && it.city.equals(city, ignoreCase = true) }
        val byKind = KID_ORDER.associateWith { kind ->
            here.filter { it.category == kind }.sortedWith(compareByDescending<TravelVenue> { osmRank(it) + if (it.description.startsWith("Playground")) 3 else 0 }.thenBy { it.id })
        }
        val out = LinkedHashMap<String, TravelVenue>()
        var round = 0
        while (out.size < n && round < 3) {
            for (kind in KID_ORDER) {
                byKind[kind]?.getOrNull(round)?.let { if (out.size < n) out.putIfAbsent(it.id, it) }
            }
            round++
        }
        for (hit in osmSights(city, n)) if (out.size < n) out.putIfAbsent(hit.venue.id, hit.venue)
        return out.values.map { Hit(it, 0.0) }
    }

    /** The map's [n] best known sights in [city]: museums, attractions, parks with a Wikidata entry... */
    fun osmSights(city: String, n: Int): List<Hit> = data.venues
        .filter { it.status == OSM && it.city.equals(city, ignoreCase = true) && isSight(it) }
        .sortedWith(compareByDescending<TravelVenue> { osmRank(it) }.thenBy { it.id })
        .take(n)
        .map { Hit(it, 0.0) }

    private class Intent(regex: String, val matches: (TravelVenue) -> Boolean) {
        val pattern = unicodeRegex(regex)
    }

    companion object {
        /** Places from the downloaded city map (OpenStreetMap), see CityMapPacks. */
        const val OSM = "osm"
        private const val OSM_SIGHTS = 5
        /** Map places that are services, not things to see or do. */
        private val SERVICE_KINDS = setOf("restaurant", "cafe", "pharmacy", "hospital")
        /** What a family looks for first on a city map, in this order. */
        private val KID_ORDER = listOf(
            "zoo", "aquarium", "theme_park", "water_park", "park_playground", "indoor_play", "planetarium",
            "museum", "entertainment_centre", "beach_open_space",
        )
        private val SIGHT_KINDS = setOf("museum", "zoo", "aquarium", "theme_park", "water_park", "planetarium")

        private fun isSight(v: TravelVenue): Boolean = v.category !in SERVICE_KINDS && (
            v.category in SIGHT_KINDS || v.description.startsWith("Tourist attraction") || v.card.contains("\nWikidata: ")
            )

        /** How well known and how fully described a map place is: a Wikidata entry counts most, then every known line. */
        fun osmRank(v: TravelVenue): Int =
            (if (v.card.contains("\nWikidata: ") || v.card.contains("\nWikipedia: ")) 20 else 0) +
                (if (v.description.startsWith("Tourist attraction") || v.category in SIGHT_KINDS) 5 else 0) +
                v.card.lineSequence().count { ':' in it && !it.endsWith("UNKNOWN") }

        private val COMPACT_KEEP = listOf("About:", "Ages:", "Indoor:", "Closed:", "Free entry:", "For kids:")
        private val PRICE_WORDS = Regex("free|cheap|price|cost|ticket|budget")

        /** A card cut to what a list answer needs: the header line (id, name, kind) and a few short lines. */
        fun compactCard(card: String, keepPrices: Boolean): String =
            keepLines(card, if (keepPrices) COMPACT_KEEP + "Prices:" else COMPACT_KEEP)

        /** The header line and the lines starting with one of [prefixes]. */
        fun keepLines(card: String, prefixes: List<String>): String {
            val lines = card.split('\n')
            return (listOf(lines.first()) + lines.drop(1).filter { line -> prefixes.any { line.startsWith(it) } }).joinToString("\n")
        }

        /**
         * Which card lines answer which question words. Measured on the 192 casual test questions: sending
         * only the asked field (plus About, so a nickname like "go-karts" still matches the venue) kept 91%
         * content-correct with ~10% fewer prompt tokens on average and about half for a named venue; without
         * About, "where is coral bay go-karts" was refused.
         */
        private val FIELDS: List<Pair<Regex, List<String>>> = listOf(
            "\\b(price|prices|cost|costs|ticket|tickets|fee|fees|how much|pay|paid|entry|admission|free|cheap|expensive)\\b" to listOf("Prices:", "Free entry:"),
            "\\b(open|opens|opening|hours|close|closes|closing|closed|when|time|times|today|tomorrow|monday|tuesday|wednesday|thursday|friday|saturday|sunday|weekend)\\b" to listOf("Opening hours:", "Closed:"),
            "\\b(address|where|located|location|find|get there|directions|map|area)\\b" to listOf("Address:", "Area:", "Map:"),
            "\\b(phone|call|contact|number|telephone)\\b" to listOf("Phone:"),
            "\\b(website|site|web|online|book|booking|url)\\b" to listOf("Website:"),
            "\\b(age|ages|old|toddler|toddlers|baby|babies|teen|teens|teenager|infant|years)\\b" to listOf("Ages:", "For kids:"),
            "\\b(indoor|indoors|outdoor|outdoors|inside|outside|rain|rainy)\\b" to listOf("Indoor:"),
        ).map { (rx, lines) -> unicodeRegex(rx) to lines }
        private val FIELD_ALWAYS = listOf("Closed:", "Not known:", "About:", "Also called:")

        const val NO_MATCH = "(no matching venues found)"
        private const val OUTSIDE_CITY = "outside_city"

        /** bm25 column weights: name, aliases, category, area, description, extras. */
        private val VENUE_WEIGHTS = doubleArrayOf(10.0, 8.0, 3.0, 2.0, 1.0, 2.0)
        private val DROPPED_WEIGHTS = doubleArrayOf(1.0)

        /**
         * Python's Unicode `\w` and `\b`, spelled out. The JVM's `\w` is
         * ASCII-only unless `(?U)` is set, and Android's ICU regex rejects
         * `(?U)` outright (PatternSyntaxException the first time this class
         * loads). Explicit classes mean the same on both.
         */
        private const val W = "[\\p{L}\\p{N}_]"
        private const val B = "(?:(?<!$W)(?=$W)|(?<=$W)(?!$W))"

        private fun unicodeRegex(pattern: String): Regex = Regex(pattern.replace("\\b", B).replace("\\w", W))

        private val WORD = unicodeRegex("\\w+")
        private val GENERAL_SKIP = setOf("theatre", "other", "temple_cultural")
        /** bm25 below this: the question names a venue ("cafe at CurioCity" -7.8, "zoo by bus" -5.8; "cheap places to eat" -4.7). */
        private const val NAMED_VENUE_SCORE = -5.5

        private val CITY_WORDS = setOf("colombo", "kaunas", "paphos", "pafos", "sarajevo", "pristina", "prishtina")

        /** Kinds of place the data has none of: what the fixed note names, and the words that ask for it. */
        private val OFF_TOPICS = listOf(
            Triple("restaurants or places to eat", unicodeRegex("\\b(eat|eating|food|restaurants?|cafes?|caf\u00e9s?|dinner|lunch|breakfast|brunch|pizza|burgers?|ice cream|snacks?|street food|dining)\\b"), setOf("restaurant", "cafe")),
            Triple("hotels or places to stay", unicodeRegex("\\b(hotels?|hostels?|apartments?|airbnb|accommodation|where to stay|place to stay|places to stay)\\b"), emptySet()),
            Triple("transport", unicodeRegex("\\b(taxis?|bus|buses|airport|car rental|rent a car|uber|bolt)\\b"), emptySet()),
            Triple("shops or nightlife", unicodeRegex("\\b(nightlife|pubs?|souvenirs?|pharmacy|pharmacies|supermarkets?)\\b"), setOf("pharmacy")),
        )

        private val STOP = (
            "a an the is are was were be to of in on at for and or with what whats which who where when how " +
                "much many does do did can could i we my our me you your it its this that there any some about " +
                "tell please kids kid children child family families place places good best near city visit open time go take"
            ).split(' ').toSet()
        private val AR_STOP = "في من على عن الى إلى هل ما ماذا كم متى أين اين هو هي مع او أو و ال ده دي فيه فين ايه إيه امتى بكام عايز عاوز"
            .split(' ').toSet()

        private fun inCategories(vararg c: String): (TravelVenue) -> Boolean = { it.category in c }

        private val INTENTS = listOf(
            Intent("\\b(animals?|zoos?|aquariums?|wildlife|birds?|fish|sharks?|bears?|reptiles?)\\b", inCategories("zoo", "aquarium")),
            Intent("\\b(museums?|planetarium|history|science|exhibitions?)\\b", inCategories("museum", "planetarium")),
            Intent("\\b(indoors?|inside|rain|rainy|raining|bad weather|cold day)\\b") { it.indoor },
            Intent("\\b(parks?|playgrounds?|green|picnic|beach(es)?|outdoors?)\\b", inCategories("park_playground", "beach_open_space")),
            Intent("\\b(free|no cost|cheap|budget|without paying)\\b") { it.free },
            Intent("\\b(water ?parks?|aqua ?parks?|slides?|swim(ming)?|pools?)\\b") { v ->
                v.category == "water_park" || listOf("pool", "swim", "water slide").any { v.description.contains(it, ignoreCase = true) }
            },
            Intent(
                "\\b(rides?|games?|theme ?parks?|amusement|play ?(area|centre|center|ground)?|trampolines?|arcades?|karting|bowling)\\b",
                inCategories("theme_park", "entertainment_centre", "indoor_play"),
            ),
        )

        private val GENERAL = unicodeRegex(
            "\\b(tour|trip|things to do|what to do|(what|where) (should|can|could) (we|i) (do|go|visit|take)|" +
                "where (to|can we|should we|could we) go|where\\s*\\?|recommend\\w*|ideas?|activit\\w*|day out|sightseeing|attractions?|places?|" +
                "visit|see|sights?|landmarks?|worth|famous|must)\\b",
        )

        /** Same terms as Python `fts_query`: words minus stop words, each FTS-tokenized (a word with '_' becomes a phrase). */
        fun queryTerms(question: String): List<List<String>> =
            WORD.findAll(question.lowercase()).map { it.value }
                .filter { it !in STOP && it !in AR_STOP && it.codePointCount(0, it.length) > 1 }
                .distinct()
                .map { tokenize(it) }
                .filter { it.isNotEmpty() }
                .toList()

        /** SQLite FTS5 `unicode61 remove_diacritics 2`: lowercase, strip accents, split on anything not a letter/number. */
        fun tokenize(text: String): List<String> {
            val folded = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var i = 0
            while (i < folded.length) {
                val cp = folded.codePointAt(i)
                i += Character.charCount(cp)
                when (Character.getType(cp)) {
                    Character.NON_SPACING_MARK.toInt() -> Unit
                    Character.UPPERCASE_LETTER.toInt(), Character.LOWERCASE_LETTER.toInt(), Character.TITLECASE_LETTER.toInt(),
                    Character.MODIFIER_LETTER.toInt(), Character.OTHER_LETTER.toInt(), Character.DECIMAL_DIGIT_NUMBER.toInt(),
                    Character.LETTER_NUMBER.toInt(), Character.OTHER_NUMBER.toInt(), Character.PRIVATE_USE.toInt(),
                    -> cur.appendCodePoint(cp)
                    else -> if (cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0) }
                }
            }
            if (cur.isNotEmpty()) out += cur.toString()
            return out
        }
    }
}

/**
 * SQLite FTS5's `bm25()` (k1 = 1.2, b = 0.75) for an OR of prefix phrases
 * (`"word"*`), over documents given as per-column token lists. Scores are
 * negative, lower is better — the same numbers SQLite returns, which matters
 * because [TravelRetriever] compares them against fixed thresholds.
 */
object Bm25 {
    private const val K1 = 1.2
    private const val B = 0.75

    fun search(docs: List<List<List<String>>>, weights: DoubleArray, terms: List<List<String>>): Map<Int, Double> {
        val n = docs.size
        if (n == 0 || terms.isEmpty()) return emptyMap()
        val avgdl = docs.sumOf { d -> d.sumOf { it.size } }.toDouble() / n
        // hits[doc][term][column]
        val hits = docs.map { d -> terms.map { p -> IntArray(d.size) { c -> phraseHits(d[c], p) } } }
        val idf = terms.indices.map { t ->
            val nHit = hits.count { doc -> doc[t].any { it > 0 } }
            val v = ln((n - nHit + 0.5) / (nHit + 0.5))
            if (v > 0) v else 1e-6
        }
        val out = HashMap<Int, Double>()
        for (d in 0 until n) {
            if (hits[d].none { cols -> cols.any { it > 0 } }) continue
            val dl = docs[d].sumOf { it.size }
            var score = 0.0
            for (t in terms.indices) {
                var f = 0.0
                for (c in hits[d][t].indices) f += weights.getOrElse(c) { 1.0 } * hits[d][t][c]
                score += idf[t] * (f * (K1 + 1)) / (f + K1 * (1 - B + B * dl / avgdl))
            }
            out[d] = -score
        }
        return out
    }

    /** Occurrences of [phrase] in [column]; its last token matches as a prefix, like FTS5 `"a b"*`. */
    private fun phraseHits(column: List<String>, phrase: List<String>): Int {
        val k = phrase.size
        var count = 0
        for (i in 0..column.size - k) {
            var ok = true
            for (j in 0 until k - 1) if (column[i + j] != phrase[j]) { ok = false; break }
            if (ok && column[i + k - 1].startsWith(phrase[k - 1])) count++
        }
        return count
    }
}

/** Turning the model's raw output into what the screen shows. */
object TravelAnswerText {
    private val THINK_BLOCK = Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL)
    private val TURN_MARKERS = listOf("<|im_end|>", "<|endoftext|>", "<|im_start|>")
    // The city part can have a hyphen too ("cluj-napoca/osm-w123").
    private val CITATION = Regex("\\[([a-z0-9-]+/[a-z0-9-]+)]")

    class Checked(val text: String, val dropped: Int)

    private val LIST_LINE = Regex("^\\s*(?:[-*•]|\\d+[.)])\\s+(.*)$")

    /**
     * The guide's guard against made-up places, for any model (an untrained one most of all): a list
     * line that cites only ids that were not in the context, or cites nothing and names no place from
     * the context, is removed. Plain sentences stay (an answer can say "I don't have that").
     */
    fun dropUnsupported(answer: String, context: List<TravelVenue>): Checked {
        val ids = context.map { it.id }.toSet()
        val names = context.map { fold(it.name.substringBefore(" (")) }.filter { it.length >= 3 }
        var dropped = 0
        val kept = answer.lines().filter { line ->
            val item = LIST_LINE.find(line)?.groupValues?.get(1) ?: return@filter true
            val cited = citedIds(item)
            val ok = if (cited.isNotEmpty()) cited.any { it in ids } else fold(item).let { f -> names.any { f.contains(it) } }
            if (!ok) dropped++
            ok
        }
        return Checked(if (dropped == 0) answer else kept.joinToString("\n"), dropped)
    }

    private fun fold(s: String): String =
        java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    /** Strips an empty Qwen think block, leaked turn markers and an attribution footer. */
    fun clean(raw: String): String {
        var text = raw.substringBefore("\n\n---\n")
        text = THINK_BLOCK.replace(text, "")
        if (text.trimStart().startsWith("<think>")) text = text.substringAfter("</think>", "")
        for (marker in TURN_MARKERS) text = text.substringBefore(marker)
        return text.trim()
    }

    /** Venue ids the answer cites, in order of first mention. */
    fun citedIds(answer: String): List<String> = CITATION.findAll(answer).map { it.groupValues[1] }.distinct().toList()

    /** Text still streaming in, ready to show: cleaned, citations removed, a half-written "[city/sl" cut off. */
    fun forDisplay(partial: String): String {
        var text = clean(partial)
        val open = text.lastIndexOf('[')
        if (open >= 0 && text.indexOf(']', open) < 0) text = text.substring(0, open)
        val marker = text.lastIndexOf('<')
        if (marker >= 0 && text.indexOf('>', marker) < 0) text = text.substring(0, marker)
        return withoutCitations(text)
    }

    /**
     * "<intro, any language>: Name [id]; Name [id]; ..." and nothing else: a bare list of places.
     * One place counts only when it is just its name ("Opening hours: Daily 08:30 [id]" stays as it is).
     */
    private val VERIFIED_LIST = Regex("""^([^\n\[\]]{3,200}?):\s*((?:[^\[\]\n:]+?\[[a-z0-9-]+/[a-z0-9-]+\][\s;،,.]*)+)$""")
    // Two lowercase letters before the stop, so "the old S. Darius..." is not cut at the initial.
    private val FIRST_SENTENCE = Regex("""^(.+?[a-z0-9)]{2}[.!?])(\s|$)""", RegexOption.DOT_MATCHES_ALL)

    /** "• Name: first sentence of its verified description [id]". */
    fun placeLine(venue: TravelVenue, lang: String = "en", tagMap: Boolean = true): String {
        var d = venue.description.trim()
        // A map place's description is whatever its OpenStreetMap entry says, often in the local language
        // (a Lithuanian paragraph in an English answer): then just the kind of place.
        if (venue.status == TravelRetriever.OSM && lang == "en" && !looksEnglish(d)) d = kindLine(venue)
        val first = venue.short[lang] ?: (FIRST_SENTENCE.find(d)?.groupValues?.get(1) ?: d).take(220)
        // A map place is said to be one: only our checked places are "verified".
        val from = if (venue.status == TravelRetriever.OSM && tagMap) " (OpenStreetMap)" else ""
        return if (first.isEmpty()) "• ${venue.name}$from [${venue.id}]" else "• ${venue.name}: $first$from [${venue.id}]"
    }

    private val ENGLISH_WORDS = setOf("the", "a", "an", "of", "and", "in", "with", "is", "for", "to", "on", "at", "from", "by")

    /** Mostly plain Latin letters and at least one common English word. */
    fun looksEnglish(text: String): Boolean {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return false
        if (letters.count { it.code > 127 } * 20 > letters.length) return false
        return Regex("[A-Za-z]+").findAll(text.lowercase()).any { it.value in ENGLISH_WORDS }
    }

    private val KINDS = mapOf(
        "museum" to "Museum", "zoo" to "Zoo", "aquarium" to "Aquarium", "theme_park" to "Theme park",
        "water_park" to "Water park", "planetarium" to "Planetarium", "park_playground" to "Park",
        "beach_open_space" to "Beach or open space", "theatre" to "Theatre or cinema", "restaurant" to "Restaurant",
        "cafe" to "Cafe", "pharmacy" to "Pharmacy", "hospital" to "Hospital", "mall_with_kids_zone" to "Shopping mall",
        "indoor_play" to "Indoor play centre", "entertainment_centre" to "Entertainment centre",
    )

    private fun kindLine(venue: TravelVenue): String = "${KINDS[venue.category] ?: "Place to visit"} in ${venue.city}."

    /**
     * Makes a terse answer useful without letting anything new in: a bare
     * "my verified list includes: A [id]; B [id]" gets one line per place
     * from its verified description, and an answer that cites no
     * place ("I don't have verified information...", in any language) gets
     * the retrieved places as the closest alternatives. Only text from the data is added.
     */
    /**
     * One "• place" line each; when every place is from the city map, "(OpenStreetMap)" is said once
     * under the list, not after every place.
     */
    fun placeLines(venues: List<TravelVenue>, lang: String = "en"): String {
        val allMap = venues.isNotEmpty() && venues.all { it.status == TravelRetriever.OSM }
        val lines = venues.joinToString("\n") { placeLine(it, lang, tagMap = !allMap) }
        return if (allMap) "$lines\n(All from OpenStreetMap, not checked by hand.)" else lines
    }

    /** Whether [answer] names one of [venues] (by name, no "[id]" needed: a general model seldom cites ids). */
    fun namesAny(answer: String, venues: List<TravelVenue>): Boolean {
        val f = fold(answer)
        return venues.any { v -> fold(v.name.substringBefore(" (")).let { it.length >= 4 && f.contains(it) } }
    }

    fun enrich(answer: String, retrieved: List<TravelVenue>, byId: (String) -> TravelVenue?, lang: String = "en", general: Boolean = false): String {
        val list = VERIFIED_LIST.find(answer.trim())
        if (list != null) {
            val venues = citedIds(list.groupValues[2]).map { byId(it) }
            val bareName = venues.size == 1 && venues[0] != null &&
                CITATION.replace(list.groupValues[2], "").trim(' ', '.', ';', ',').lowercase() in
                setOf(venues[0]!!.name.lowercase(), venues[0]!!.name.substringBefore(" (").lowercase())
            if (venues.isNotEmpty() && venues.all { it != null } && (venues.size >= 2 || bareName)) {
                // The model says "my verified list" for every list; with map places in it, that is not true.
                val intro = if (venues.any { it!!.status == TravelRetriever.OSM }) {
                    list.groupValues[1].replace("my verified list includes", "places I know of include", ignoreCase = true)
                        .replace("my verified list", "the places I know of", ignoreCase = true)
                } else {
                    list.groupValues[1]
                }
                return intro + ":\n" + placeLines(venues.map { it!! }, lang)
            }
        }
        // A general question in a city known only from its map, and the small model refused ("I don't have
        // verified information about a child attraction"): the map's places are the answer, no refusal first.
        // A model that names places without "[ids]" (Qwen, LFM in the chat) answered from the context: its words stay.
        if (citedIds(answer).isEmpty() && namesAny(answer, retrieved)) return answer
        if (general && citedIds(answer).isEmpty() && retrieved.isNotEmpty() && retrieved.all { it.status == TravelRetriever.OSM }) {
            val city = retrieved.map { it.city }.distinct().singleOrNull()
            if (city != null) return TravelLanguage.mapHeader(city) + "\n" + placeLines(retrieved, lang)
        }
        // No venue cited: the asked thing is not in the data, in whatever language the answer says so.
        if (citedIds(answer).isEmpty() && retrieved.isNotEmpty()) {
            val city = retrieved.map { it.city }.distinct().singleOrNull()
            return answer.trimEnd() + "\n\n" + TravelLanguage.closestHeader(lang, city.orEmpty()) + "\n" +
                placeLines(retrieved, lang)
        }
        return answer
    }

    /** The answer without its "[city/slug]" citations, for reading. */
    fun withoutCitations(answer: String): String =
        tidy(CITATION.replace(answer, "").replace(Regex(" +([.,;:!?])"), "$1").replace(Regex(" {2,}"), " ").trim())

    private val AS_OF = Regex("""\s*\(as of ([0-9]{4}-[0-9]{2}(?:-[0-9]{2})?)\)""")
    private val BULLET = Regex("""(?m)^\s*[*-]\s+""")

    /**
     * Plain text for a TextView: "**bold**" markers dropped, "* item" lines as "• item",
     * and a price date repeated after every price ("17.7 USD (as of 2026-12); 8.85 USD (as of 2026-12)")
     * said once at the end instead.
     */
    fun tidy(text: String): String {
        var out = BULLET.replace(text.replace("**", ""), "• ")
        val dates = AS_OF.findAll(out).map { it.groupValues[1] }.toList()
        if (dates.size >= 2 && dates.distinct().size == 1) {
            out = AS_OF.replace(out, "")
            out = out.trimEnd() + "\n(prices as of ${dates[0]})"
        }
        return out
    }
}
