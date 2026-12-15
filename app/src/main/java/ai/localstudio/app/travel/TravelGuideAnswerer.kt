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
    private val venuesById = data.venues.associateBy { it.id }

    /** [timing]: where the time went ("model load 9.8 s · read 412 tokens 14.2 s · wrote 31 tokens 3.9 s"), from the runtime's own log lines. */
    class Reply(val raw: String, val contextText: String, val timing: String?)

    /** Null when the model is not installed. [onPartial] gets the cleaned text so far, citations removed. */
    suspend fun answer(retrieved: TravelRetriever.Result, question: String, onPartial: ((String) -> Unit)? = null): Reply? {
        val source = container.travelGuideSource(data.modelRepo, data.systemPrompt) ?: return null
        val contextText = fitContext(retrieved, question, source.contextTokens)
        val marker = "asking #" + System.nanoTime()
        container.appLog.record("TRAVEL", marker)
        val reply = container.heavyOperations.track {
            withOperationTimeout(GENERATION_TIMEOUT_MS, GENERATION_DEADLINE_MS) {
                source.orchestrator.handle(
                    UserRequest(
                        conversationId = "travel-" + System.currentTimeMillis(),
                        text = "Context:\n$contextText\n\nQuestion: $question",
                        memoryEnabled = false,
                    ),
                    onPartialText = onPartial?.let { sink -> { partial -> sink(TravelAnswerText.forDisplay(partial)) } },
                )
            }
        }
        val also = retrieved.alsoFor(reply.text)
        val text = TravelAnswerText.enrich(TravelAnswerText.clean(reply.text), retrieved.venues.map { it.venue }, venuesById::get, TravelLanguage.detect(question))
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

        const val GENERATION_TIMEOUT_MS = 120_000L
        const val GENERATION_DEADLINE_MS = 300_000L

        @Volatile
        private var cached: TravelGuideData? = null

        fun loadData(context: Context): TravelGuideData = cached ?: TravelGuideData.parse(
            context.assets.open(TravelGuideData.ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() },
        ).also { cached = it }
    }
}
