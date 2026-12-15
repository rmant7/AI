package ai.localstudio.app.travel

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Offline city packs: one zip per city, downloaded once, then the map works
 * with no internet. A pack holds
 *   map.pmtiles                      the city's vector map (OpenStreetMap, Protomaps schema)
 *   places.json                      every named place OpenStreetMap has there, as [TravelVenue] cards
 *   fonts/NotoSansRegular/N-M.pbf    the glyphs the map's labels are drawn with
 * Built on a PC by scripts/osm_city_pack.py + scripts/make_map_pack.ps1 (TravelModel repo).
 */
object CityMapPacks {

    /** Where the packs are published; one `<slug>.zip` per city. */
    const val BASE_URL = "https://huggingface.co/datasets/omarhatem33/TravelModel-city-maps/resolve/main/"

    const val FONT = "NotoSansRegular"

    fun slug(city: String): String = city.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    fun dir(context: Context, city: String): File = File(context.getExternalFilesDir(null) ?: context.filesDir, "maps/${slug(city)}")

    fun mapFile(context: Context, city: String): File = File(dir(context, city), "map.pmtiles")

    fun isInstalled(context: Context, city: String): Boolean = mapFile(context, city).isFile && File(dir(context, city), "places.json").isFile

    /** Size on disk in bytes, 0 when not installed. */
    fun sizeOnDisk(context: Context, city: String): Long =
        dir(context, city).takeIf { it.isDirectory }?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    fun delete(context: Context, city: String) {
        dir(context, city).deleteRecursively()
        cachedPlaces.remove(slug(city))
    }

    @Serializable
    private data class PlacesFile(
        val city: String = "",
        val attribution: String = "",
        /** west, south, east, north of the map. */
        val bbox: List<Double> = emptyList(),
        val venues: List<TravelVenue> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val cachedPlaces = HashMap<String, List<TravelVenue>>()

    /** The pack's OpenStreetMap places for [city], empty when the pack is not downloaded. */
    @Synchronized
    fun places(context: Context, city: String): List<TravelVenue> {
        val key = slug(city)
        cachedPlaces[key]?.let { return it }
        val file = File(dir(context, city), "places.json")
        if (!file.isFile) return emptyList()
        return json.decodeFromString(PlacesFile.serializer(), file.readText(Charsets.UTF_8)).venues.also { cachedPlaces[key] = it }
    }

    /** The pack's map area (west, south, east, north), null when the pack is not downloaded. */
    fun bbox(context: Context, city: String): List<Double>? {
        val file = File(dir(context, city), "places.json")
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(PlacesFile.serializer(), file.readText(Charsets.UTF_8)).bbox }
            .getOrNull()?.takeIf { it.size == 4 }
    }

    /**
     * Downloads and unpacks [city]'s pack (blocking: call off the main thread).
     * [onProgress] gets bytes done and the total (-1 when the server does not say).
     * Unpacks into a temporary folder first, so a broken download never leaves half a pack.
     */
    fun download(context: Context, city: String, onProgress: (Long, Long) -> Unit) {
        val target = dir(context, city)
        val tmp = File(target.parentFile, "${target.name}.part")
        tmp.deleteRecursively()
        tmp.mkdirs()
        var conn = URL(BASE_URL + slug(city) + ".zip").openConnection() as HttpURLConnection
        // Hugging Face answers with a redirect to its CDN, sometimes across hosts, which HttpURLConnection does not follow by itself.
        var hops = 0
        while (true) {
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            if (code in 300..399 && hops < 5) {
                val next = URL(conn.url, conn.getHeaderField("Location"))
                conn.disconnect()
                conn = next.openConnection() as HttpURLConnection
                hops++
                continue
            }
            if (code != 200) throw IllegalStateException("HTTP $code for ${conn.url}")
            break
        }
        val total = conn.contentLengthLong
        var done = 0L
        val counting = object : java.io.FilterInputStream(conn.inputStream) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it > 0) { done += it; onProgress(done, total) } }
        }
        val root = tmp.canonicalPath + File.separator
        ZipInputStream(counting.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(tmp, entry.name)
                if (!out.canonicalPath.startsWith(root)) throw SecurityException("bad entry ${entry.name}")
                if (entry.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                out.outputStream().use { zip.copyTo(it) }
            }
        }
        conn.disconnect()
        if (!File(tmp, "map.pmtiles").isFile || !File(tmp, "places.json").isFile) {
            tmp.deleteRecursively()
            throw IllegalStateException("pack for $city has no map.pmtiles or places.json")
        }
        target.deleteRecursively()
        if (!tmp.renameTo(target)) throw IllegalStateException("could not move the pack into place")
        cachedPlaces.remove(slug(city))
    }
}
