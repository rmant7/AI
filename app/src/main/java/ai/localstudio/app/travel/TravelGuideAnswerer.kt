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
        val text = TravelAnswerText.enrich(TravelAnswerText.clean(reply.text), retrieved.venues.map { it.venue }, venuesById::get)
        return Reply(if (also.isEmpty()) text else text.trimEnd() + "\n\n" + also, contextText, TravelTiming.summary(container.appLog.readAll().substringAfterLast(marker, "")))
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
        const val GENERATION_TIMEOUT_MS = 120_000L
        const val GENERATION_DEADLINE_MS = 300_000L

        @Volatile
        private var cached: TravelGuideData? = null

        fun loadData(context: Context): TravelGuideData = cached ?: TravelGuideData.parse(
            context.assets.open(TravelGuideData.ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() },
        ).also { cached = it }
    }
}
