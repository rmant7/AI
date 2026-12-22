package ai.localstudio.app.travel

import android.content.Context
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer

/**
 * Every city an offline pack exists for: cities.json next to the packs (built by
 * scripts/build_city_catalog.py from the site's own city list, its ids kept). A copy ships in
 * the app's assets; a newer one is fetched from the packs' home when there is internet, so
 * new cities show up without an app update. The city fields search it: "Par" -> Paris, France.
 */
object CityCatalog {

    @Serializable
    data class City(
        val id: Int,
        val name: String,
        val country: String = "",
        val slug: String,
        val lat: Double,
        val lon: Double,
        @SerialName("zip_mb") val zipMb: Double = 0.0,
        val places: Int = 0,
    ) {
        /** What the city fields show and accept: "Paris, France". */
        val label: String get() = if (country.isBlank()) name else "$name, $country"
    }

    @Serializable
    private data class FileBody(val version: Int = 1, val cities: List<City> = emptyList())

    private const val FILE = "cities.json"
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var cached: List<City>? = null

    fun all(context: Context): List<City> = cached ?: synchronized(this) {
        cached ?: run {
            val downloaded = File(context.filesDir, FILE).takeIf { it.isFile }?.let { f -> runCatching { parse(f.readText()) }.getOrNull() }
            val bundled = runCatching { context.assets.open(FILE).bufferedReader().use { parse(it.readText()) } }.getOrDefault(emptyList())
            withWorld(context, downloaded?.takeIf { it.size >= bundled.size } ?: bundled).also { cached = it }
        }
    }

    /**
     * [packs] (the cities with a ready-made pack) and then every other city of the site's list
     * (assets/world_cities.tsv: id, name, country, lat, lon), so any of them can be picked: the map
     * moves there and an area around it is downloaded. Typing a country lists its cities.
     */
    private fun withWorld(context: Context, packs: List<City>): List<City> {
        val ids = packs.map { it.id }.toHashSet()
        val world = runCatching {
            context.assets.open(WORLD_FILE).bufferedReader().useLines { lines ->
                lines.mapNotNull { line ->
                    val p = line.split('\t')
                    if (p.size < 5) return@mapNotNull null
                    val id = p[0].toIntOrNull() ?: return@mapNotNull null
                    if (id in ids) return@mapNotNull null
                    City(id, p[1], p[2], CityMapPacks.slug(p[1]), p[3].toDouble(), p[4].toDouble())
                }.toList()
            }
        }.getOrDefault(emptyList())
        return packs + world.sortedBy { it.label }
    }

    private const val WORLD_FILE = "world_cities.tsv"

    /** The list's city nearest to ([lat], [lon]). */
    fun nearest(context: Context, lat: Double, lon: Double): City? {
        val k = Math.cos(Math.toRadians(lat))
        return all(context).minByOrNull { c -> val dx = (c.lon - lon) * k; val dy = c.lat - lat; dx * dx + dy * dy }
    }

    private fun parse(text: String): List<City> = json.decodeFromString(FileBody.serializer(), text).cities

    /** Fetches the newest list (blocking: call off the main thread). True when it changed. */
    fun refresh(context: Context): Boolean = runCatching {
        val conn = URL(CityMapPacks.BASE_URL + FILE).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "LocalAiStudio/0.1 (Android)")
            if (conn.responseCode != 200) return@runCatching false
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val fresh = parse(text)
            val merged = withWorld(context, fresh)
            if (fresh.isEmpty() || merged == cached) return@runCatching false
            File(context.filesDir, FILE).writeText(text)
            cached = merged
            true
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    /** The city a typed or picked text means: "Paris, France", "paris" or "Paris". */
    fun find(context: Context, text: String): City? {
        val t = fold(text.trim())
        if (t.isEmpty()) return null
        val cities = all(context)
        return cities.firstOrNull { fold(it.label) == t } ?: cities.firstOrNull { fold(it.name) == t }
    }

    private val PREPOSITIONS = setOf("in", "to", "near", "around", "at", "visit", "visiting", "from", "about")

    /**
     * A catalog city the question names ("What to visit in Guernsey?"), null when none. A name counts
     * when it is capitalized or follows "in", "to"...: "Male" (Maldives) is not every "male" in a question.
     */
    fun mentioned(context: Context, text: String): City? {
        val words = Regex("[\\p{L}][\\p{L}'-]*").findAll(text).map { it.value }.toList()
        if (words.isEmpty()) return null
        val folded = words.map { fold(it) }
        // Only cities with a map (ready-made or downloaded): the site's list has thousands of names.
        return all(context).filter { it.name.length >= 4 }.sortedByDescending { it.name.length }.firstOrNull { c ->
            val name = fold(c.name).split(Regex("[^\\p{L}'-]+")).filter { it.isNotEmpty() }
            (0..words.size - name.size).any { i ->
                name.indices.all { folded[i + it] == name[it] } &&
                    (words[i].first().isUpperCase() || (i > 0 && folded[i - 1] in PREPOSITIONS))
            } && (c.zipMb > 0 || CityMapPacks.isInstalled(context, c.name))
        }
    }

    @Volatile
    private var placeNames: Map<String, String>? = null

    /**
     * Any city or country of the site's list the text names ("Colombia", "Sochi"), as written in the list,
     * map or no map; null when none. Capitalized, or after "in", "to"..., as in [mentioned]. Countries too:
     * "Colombia" is a country, not a typo of Colombo.
     */
    fun namedPlace(context: Context, text: String): String? {
        val names = placeNames ?: synchronized(this) {
            placeNames ?: HashMap<String, String>().also { m ->
                all(context).forEach { c ->
                    if (c.name.length >= 4) m.putIfAbsent(fold(c.name), c.name)
                    if (c.country.length >= 4) m.putIfAbsent(fold(c.country), c.country)
                }
                placeNames = m
            }
        }
        val words = Regex("[\\p{L}][\\p{L}'-]*").findAll(text).map { it.value }.toList()
        for (len in 3 downTo 1) {
            for (i in 0..words.size - len) {
                if (!(words[i].first().isUpperCase() || (i > 0 && fold(words[i - 1]) in PREPOSITIONS))) continue
                names[fold(words.subList(i, i + len).joinToString(" "))]?.let { return it }
            }
        }
        return null
    }

    /** By name as the rest of the app keeps it (the city's name, no country). */
    fun byName(context: Context, name: String): City? = all(context).firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** What a city field offers: the guide's own cities first, then every catalog city as "Name, Country". */
    fun choices(context: Context, verified: List<String>): List<String> =
        (verified + all(context).filter { c -> verified.none { it.equals(c.name, ignoreCase = true) } }.map { it.label }).distinct()

    /** The city name a field's text means, null when it is no known city. */
    fun resolve(context: Context, text: String, verified: List<String>): String? {
        val t = text.trim()
        verified.firstOrNull { it.equals(t, ignoreCase = true) || fold(t).startsWith(fold(it) + ",") }?.let { return it }
        return find(context, t)?.name
    }

    /** "Paris, France" for a catalog city, the name itself for the rest. */
    fun labelOf(context: Context, name: String): String = byName(context, name)?.label ?: name

    fun fold(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
            .replace('ł', 'l').replace('ø', 'o').replace('đ', 'd').replace("ß", "ss").replace("æ", "ae")
}
