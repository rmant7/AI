package ai.localstudio.app.travel

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One children's attraction from app/src/main/assets/travel_guide.json — the
 * verified city data the TravelModel fine-tune was trained to answer from.
 * [card] is the exact text the model sees as context; [fields] are the
 * search columns (name, aliases, category, area, description, extras),
 * already tokenized the way SQLite FTS5's unicode61 tokenizer would, so
 * [TravelRetriever] ranks the same as the desktop pipeline it was tuned on.
 */
@Serializable
data class TravelVenue(
    val id: String,
    val city: String,
    val category: String,
    val indoor: Boolean,
    val free: Boolean,
    /** verified, partially_verified or outside_city. */
    val status: String,
    val description: String,
    val card: String,
    val fields: List<List<String>>,
    /** The first sentence of [description] by language code ("en", "ru", ...), for the one-line place lists; see [TravelLanguage]. */
    val short: Map<String, String> = emptyMap(),
) {
    /** "Dehiwala Zoo" out of "[colombo/dehiwala-zoo] Dehiwala Zoo | category: zoo | ...". */
    val name: String get() = card.substringAfter("] ").substringBefore(" | ").trim()

    /** The "Map: lat,lon" line of [card], or null when the card has none. */
    val latLon: Pair<Double, Double>? get() {
        val line = card.lineSequence().firstOrNull { it.startsWith("Map: ") } ?: return null
        val parts = line.removePrefix("Map: ").split(',')
        val lat = parts.getOrNull(0)?.trim()?.toDoubleOrNull() ?: return null
        val lon = parts.getOrNull(1)?.trim()?.toDoubleOrNull() ?: return null
        return lat to lon
    }
}

/** A place that was looked at and left out on purpose (closed, not for kids, ...): lets the model say why. */
@Serializable
data class DroppedSeed(
    val city: String,
    val seed: String,
    val status: String,
    val reason: String,
    val tokens: List<String>,
)

@Serializable
data class TravelGuideData(
    val version: Int,
    /** Hugging Face repo of the fine-tuned GGUF, added as a custom model. */
    @SerialName("model_repo") val modelRepo: String,
    /** The system prompt the model was fine-tuned with, verbatim. */
    @SerialName("system_prompt") val systemPrompt: String,
    val cities: List<String>,
    val venues: List<TravelVenue>,
    val dropped: List<DroppedSeed>,
) {
    companion object {
        const val ASSET_PATH = "travel_guide.json"
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): TravelGuideData = json.decodeFromString(serializer(), text)
    }
}
