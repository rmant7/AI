package ai.localstudio.app.travel

import ai.localstudio.app.AppContainer
import ai.localstudio.core.engine.UserRequest
import ai.localstudio.core.runtime.withOperationTimeout
import android.content.Context

/**
 * One travel question, the way TravelModel was trained: retrieved venue
 * cards as "Context:", then "Question:", under the fine-tuning system
 * prompt, no history. Shared by the Travel guide screen and the main chat
 * (when the chat's only model is TravelModel).
 */
class TravelGuideAnswerer(private val container: AppContainer, val data: TravelGuideData) {

    val retriever = TravelRetriever(data)
    val cities = TravelCityMatcher(data.cities)
    val inputCheck = TravelInputCheck(data)
    private val venuesById = HashMap(data.venues.associateBy { it.id })
    private var withMap: Triple<String, Int, TravelRetriever>? = null

    /**
     * The search for [city]: our checked places, plus every place of the
     * city's downloaded map (OpenStreetMap) when it is there, so "what to
     * visit" and "where to eat" get real places, not only the checked ones.
     * A map place that is one of our checked places (same name, or within
     * 150 m with a similar name) is left out, so a place is never listed twice.
     */
    @Synchronized
    fun retrieverFor(city: String): TravelRetriever {
        val osm = runCatching { CityMapPacks.places(container.androidContext, city) }.getOrDefault(emptyList())
        if (osm.isEmpty()) return retriever
        withMap?.takeIf { it.first == city && it.second == osm.size }?.let { return it.third }
        val ours = data.venues.filter { it.city.equals(city, ignoreCase = true) }
        val extra = osm.filter { o -> ours.none { sameRealPlace(it, o) } }
        extra.forEach { venuesById[it.id] = it }
        return TravelRetriever(data.copy(venues = data.venues + extra)).also { withMap = Triple(city, osm.size, it) }
    }

    /** [timing]: where the time went ("model load 9.8 s · read 412 tokens 14.2 s · wrote 31 tokens 3.9 s"), from the runtime's own log lines. */
    class Reply(val raw: String, val contextText: String, val timing: String?)

    /** Null when the model is not installed. [onPartial] gets the cleaned text so far, citations removed. */
    suspend fun answer(
        retrieved: TravelRetriever.Result,
        question: String,
        model: ai.localstudio.app.models.LocalModelSeed? = null,
        onPartial: ((String) -> Unit)? = null,
    ): Reply? {
        // TravelModel and a model with its travel adapter were trained on the guide's prompt; any other model
        // read its "say you do not have verified information" as a cue to refuse, then listed places anyway
        // and wrote a second "Answer:" (Qwen 0.8B in the chat). It gets a plain request for a short list.
        val seed = model ?: container.travelGuideAnswerSeed(data.modelRepo)
        val plain = !container.isSmallTravelModel(data.modelRepo, seed) && container.activeLoraAdapters(seed.id).isEmpty()
        val source = container.travelGuideSource(data.modelRepo, if (plain) PLAIN_PROMPT else data.systemPrompt, model) ?: return null
        // One real place mapped twice ("National Museum of Qatar" and "Qatar National Museum Complex", next to each other): once.
        val retrieved = retrieved.copy(venues = retrieved.venues.fold(emptyList()) { kept, hit ->
            if (kept.any { sameRealPlace(it.venue, hit.venue) }) kept else kept + hit
        })
        val contextText = if (plain) plainContext(retrieved) else fitContext(retrieved, question, source.contextTokens)
        val marker = "asking #" + System.nanoTime()
        container.appLog.record("TRAVEL", marker)
        val reply = container.heavyOperations.track {
            withOperationTimeout(GENERATION_TIMEOUT_MS, GENERATION_DEADLINE_MS) {
                source.orchestrator.handle(
                    UserRequest(
                        conversationId = "travel-" + System.currentTimeMillis(),
                        text = if (plain) "Places:\n$contextText\n\nQuestion: $question" else "Context:\n$contextText\n\nQuestion: $question",
                        memoryEnabled = false,
                    ),
                    onPartialText = onPartial?.let { sink -> { partial -> sink(TravelAnswerText.forDisplay(partial)) } },
                )
            }
        }
        // What the model itself wrote, before any cleanup: a short answer replaced by the places list is checkable.
        container.appLog.record("TRAVEL", "model wrote ${reply.text.length} chars: " + reply.text.take(400).replace('\n', ' '))
        val also = retrieved.alsoFor(reply.text)
        val checked = TravelAnswerText.dropUnsupported(TravelAnswerText.clean(reply.text), retrieved.venues.map { it.venue })
        if (checked.dropped > 0) container.appLog.record("TRAVEL", "dropped ${checked.dropped} answer lines naming no place from the context")
        val text = TravelAnswerText.enrich(checked.text, retrieved.venues.map { it.venue }, { synchronized(this) { venuesById[it] } }, TravelLanguage.detect(question), general = retriever.isGeneral(question))
        return Reply(if (also.isEmpty()) text else text.trimEnd() + "\n\n" + also, contextText, TravelTiming.summary(container.appLog.readAll().substringAfterLast(marker, "")))
    }

    /** Where a question goes when the guide runs on a full model (see [route]). */
    sealed class Route {
        /** Not about places: answered like a normal chat question, in its own language. */
        object General : Route()
        /** About places: [englishQuery] is what the venue search runs on. */
        data class Places(val englishQuery: String) : Route()
    }

    /**
     * With a full model (Gemma + travel adapter) the question can be in any
     * language and about anything: one short call turns it into an English
     * search query, or says it is not about places. Null with the small
     * TravelModel, which cannot do this (the screen then keeps its English-only checks).
     */
    suspend fun route(question: String, city: String): Route? {
        val general = container.travelGuideSource(data.modelRepo, data.systemPrompt)?.general ?: return null
        val reply = container.heavyOperations.track {
            withOperationTimeout(GENERATION_TIMEOUT_MS, GENERATION_DEADLINE_MS) {
                general.handle(UserRequest(conversationId = "travel-route-" + System.nanoTime(), text = routePrompt(question, city), memoryEnabled = false))
            }
        }
        return parseRoute(TravelAnswerText.clean(reply.text), question)
    }

    /** A question that is not about places, answered by the full model with no venue data. Null without one. */
    suspend fun answerGeneral(question: String, onPartial: ((String) -> Unit)? = null): Reply? {
        val general = container.travelGuideSource(data.modelRepo, data.systemPrompt)?.general ?: return null
        val marker = "asking #" + System.nanoTime()
        container.appLog.record("TRAVEL", marker)
        val reply = container.heavyOperations.track {
            withOperationTimeout(GENERATION_TIMEOUT_MS, GENERATION_DEADLINE_MS) {
                general.handle(
                    UserRequest(conversationId = "travel-general-" + System.nanoTime(), text = question, memoryEnabled = false),
                    onPartialText = onPartial?.let { sink -> { partial -> sink(TravelAnswerText.forDisplay(partial)) } },
                )
            }
        }
        return Reply(reply.text, "(general question: no venue data)", TravelTiming.summary(container.appLog.readAll().substringAfterLast(marker, "")))
    }

    /**
     * The places for a model not trained on the guide: one short line each, by name ("- Lithuanian Zoo: ...").
     * The full cards start with "[kaunas/lithuanian-zoo]": Qwen 0.8B answered with those ids, which the
     * answer loses when ids are taken out (": yes, it is a museum."), then looped on them.
     */
    private fun plainContext(result: TravelRetriever.Result): String = result.venues.joinToString("\n") { hit ->
        val v = hit.venue
        fun field(key: String) = v.card.lineSequence().firstOrNull { it.startsWith("$key: ") }?.substringAfter(": ")?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("UNKNOWN", ignoreCase = true) }
        val about = (field("About") ?: v.description).let { Regex("^(.+?[.!?])(\\s|$)").find(it)?.groupValues?.get(1) ?: it }.take(200)
        val extra = listOfNotNull(field("Ages")?.let { "ages $it" }, field("Indoor")?.let { if (it == "yes") "indoor" else "outdoor" })
        "- " + v.name.substringBefore(" (") + ": " + about.trimEnd('.') + (if (extra.isEmpty()) "" else " (" + extra.joinToString(", ") + ")") + "."
    }

    /**
     * The retrieved cards, dropping from the end until the prompt fits the
     * context engine's budget (75% of the window, ~4 chars a token): a user
     * message over budget would be dropped whole, leaving the model nothing.
     */
    private fun fitContext(result: TravelRetriever.Result, question: String, contextTokens: Int): String {
        val maxChars = ((contextTokens * 0.75).toInt() - 150) * 4 - question.length - 40
        var trimmed = result
        while (trimmed.venues.size > 1 && trimmed.formatContext().length > maxChars) {
            trimmed = trimmed.copy(venues = trimmed.venues.dropLast(1))
        }
        return trimmed.formatContext()
    }

    companion object {
        /** Measured on base Gemma 4 E4B: 18 of 18 test questions sorted right, in five languages. */
        fun routePrompt(question: String, city: String): String =
            "You sort questions for a family city guide of $city. Answer with one line.\n" +
                "If the question asks where to go or what to do with kids (attractions, parks, museums, zoos, theme parks, playgrounds, " +
                "rainy-day ideas, even places that may not exist here) or about a place's hours, prices, address or ages, write " +
                "PLACES: followed by the question translated into English (always English).\n" +
                "If it is about health, medicine, food safety, general knowledge or chat, write GENERAL.\n" +
                "Examples:\n" +
                "anything indoors for a rainy day? -> PLACES: anything indoors for a rainy day?\n" +
                "what should we do tomorrow? -> PLACES: what should we do tomorrow?\n" +
                "Есть ли тут Диснейленд? -> PLACES: Is there a Disneyland here?\n" +
                "Wo ist der Spielplatz? -> PLACES: Where is the playground?\n" +
                "Какая доза парацетамола для ребёнка? -> GENERAL\n" +
                "Is it safe to swim in the sea? -> GENERAL\n\n" +
                "$question ->"

        /** The router's reply as a [Route]; anything unexpected searches with the question as asked. */
        fun parseRoute(reply: String, question: String): Route {
            val line = reply.lineSequence().map { it.trim().trim('"', '*', '`').trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            return when {
                line.startsWith("GENERAL", ignoreCase = true) -> Route.General
                line.startsWith("PLACES:", ignoreCase = true) -> {
                    val q = line.substringAfter(':').trim()
                    if (q.isEmpty() || q.length > question.length * 4 + 80) Route.Places(question) else Route.Places(q)
                }
                else -> Route.Places(question)
            }
        }

        private fun fold(name: String): String = TravelCityMatcher.fold(name).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

        /** Words that say what kind of place it is, not which one. */
        private val GENERIC = setOf(
            "the", "of", "and", "in", "at", "museum", "museums", "muziejus", "park", "parks", "zoo", "zoological", "garden", "gardens",
            "national", "city", "centre", "center", "house", "national", "lithuanian", "lithuania", "kaunas", "paphos", "pafos",
            "colombo", "sarajevo", "pristina", "prishtina", "bosnia", "herzegovina", "kosovo", "cyprus", "sri", "lanka",
        )

        private val STOP = setOf("the", "of", "and", "in", "at", "de", "la", "le", "du", "des", "del")

        private fun words(folded: String): Set<String> = folded.split(' ').filter { it.length >= 4 && it !in GENERIC }.toSet()

        /**
         * Whether map place [osm] is our checked place [ours], so it is not listed twice: the same name
         * ("War childhood museum"); or within 300 m with a shared name word or one name inside the other
         * ("The Ninth Fort Museum and Memorial" at "Ninth Fort Museum"). Not by kind alone: an old town has
         * many museums within 300 m of each other.
         */
        fun sameRealPlace(ours: TravelVenue, osm: TravelVenue): Boolean {
            val a = fold(ours.name.substringBefore(" ("))
            val b = fold(osm.name)
            if (a.isEmpty() || b.isEmpty()) return false
            if (a == b || fold(ours.name) == b) return true
            val sameWords = a.split(' ').filter { it.length > 1 }.toSet() == b.split(' ').filter { it.length > 1 }.toSet()
            val p = ours.latLon ?: return false
            val q = osm.latLon ?: return false
            val dLat = (p.first - q.first) * 111_000
            val dLon = (p.second - q.second) * 111_000 * kotlin.math.cos(Math.toRadians(p.first))
            val d2 = dLat * dLat + dLon * dLon
            if (d2 > 300.0 * 300.0) return false
            // "Lithuanian Zoo" and "Zoo of Lithuania", 115 m apart: every name word (kind words too, only "of",
            // "the"... left out) pairs up once words that share a 6-letter start count as one ("lithuanian" ~ "lithuania").
            val ca = a.split(' ').filter { it.length >= 3 && it !in STOP }
            val cb = b.split(' ').filter { it.length >= 3 && it !in STOP }
            fun pair(x: String, y: String) = x == y || (minOf(x.length, y.length) >= 6 && (x.startsWith(y) || y.startsWith(x)))
            val stems = ca.isNotEmpty() && cb.isNotEmpty() && ca.all { x -> cb.any { pair(x, it) } } && cb.all { y -> ca.any { pair(it, y) } }
            return sameWords || stems || words(a).intersect(words(b)).isNotEmpty() || (a.contains(b) || b.contains(a))
        }

        /** For a model not trained on the guide (see [answer]). */
        const val PLAIN_PROMPT =
            "You are a friendly family travel guide. The message gives a list of real places, then a question. " +
                "Answer with a short list of the places from that list that fit the question best, one line each: " +
                "the place's name, a colon, and in a few words why it fits, using only what the list says about it. " +
                "Do not add places that are not in the list, do not make up details, prices or hours, and do not " +
                "mention the list itself. If none fit, say so in one sentence. Answer in the language of the question."

        const val GENERATION_TIMEOUT_MS = 120_000L
        const val GENERATION_DEADLINE_MS = 300_000L

        @Volatile
        private var cached: TravelGuideData? = null

        fun loadData(context: Context): TravelGuideData = cached ?: TravelGuideData.parse(
            context.assets.open(TravelGuideData.ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() },
        ).also { cached = it }
    }
}
