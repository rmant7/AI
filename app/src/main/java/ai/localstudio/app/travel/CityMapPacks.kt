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
     *
     * The zip is first saved to `<slug>.zip.part`. When the connection drops
     * (a VPN or a mobile network switching, "connection abort", a timeout) it
     * waits a little and goes on from the byte it reached, like the model
     * downloads do; a later tap on Download also goes on from there. Only a
     * whole zip is unpacked, into a temporary folder first, so a broken
     * download never leaves half a pack.
     */
    fun download(context: Context, city: String, onProgress: (Long, Long) -> Unit) {
        val target = dir(context, city)
        target.parentFile?.mkdirs()
        val zip = File(target.parentFile, "${target.name}.zip.part")
        fetch(BASE_URL + slug(city) + ".zip", zip, onProgress)
        val tmp = File(target.parentFile, "${target.name}.part")
        tmp.deleteRecursively()
        tmp.mkdirs()
        try {
            unzip(zip, tmp)
        } catch (e: java.io.IOException) {
            // A damaged file is not worth resuming: start clean next time.
            zip.delete()
            tmp.deleteRecursively()
            throw IllegalStateException("the downloaded file was damaged, please try again", e)
        }
        if (!File(tmp, "map.pmtiles").isFile || !File(tmp, "places.json").isFile) {
            tmp.deleteRecursively()
            zip.delete()
            throw IllegalStateException("pack for $city has no map.pmtiles or places.json")
        }
        target.deleteRecursively()
        if (!tmp.renameTo(target)) throw IllegalStateException("could not move the pack into place")
        zip.delete()
        cachedPlaces.remove(slug(city))
    }

    private const val ATTEMPTS = 8

    /** Saves [url] into [file], resuming from [file]'s length, retrying dropped connections. */
    private fun fetch(url: String, file: File, onProgress: (Long, Long) -> Unit) {
        var lastError: Exception? = null
        var attempt = 0
        while (attempt < ATTEMPTS) {
            val before = file.length()
            try {
                if (fetchOnce(url, file, onProgress)) return
            } catch (e: java.io.IOException) {
                lastError = e
            }
            // Bytes arrived: the network works, so this does not use up an attempt.
            if (file.length() <= before) attempt++
            if (Thread.currentThread().isInterrupted) break
            try {
                Thread.sleep(minOf(2_000L * (1L shl minOf(attempt, 4)), 30_000L))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        throw lastError ?: java.io.IOException("download did not finish")
    }

    /** One request. True when [file] now holds the whole zip; an IOException when the connection broke. */
    private fun fetchOnce(url: String, file: File, onProgress: (Long, Long) -> Unit): Boolean {
        val have = if (file.isFile) file.length() else 0L
        var conn = URL(url).openConnection() as HttpURLConnection
        // Hugging Face answers with a redirect to its CDN, across hosts, which HttpURLConnection does
        // not follow by itself; following by hand also keeps the Range header on every hop.
        var hops = 0
        try {
            while (true) {
                conn.connectTimeout = 30_000
                conn.readTimeout = 60_000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", "LocalAiStudio/0.1 (Android)")
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
                val code = conn.responseCode
                if (code in 300..399 && hops < 5) {
                    val next = URL(conn.url, conn.getHeaderField("Location"))
                    conn.disconnect()
                    conn = next.openConnection() as HttpURLConnection
                    hops++
                    continue
                }
                if (code == 416 && have > 0) {
                    // Asked past the end: the file is already whole (checked when unpacking).
                    return true
                }
                if (code in 500..599 || code == 408 || code == 429) throw java.io.IOException("HTTP $code")
                if (code != 200 && code != 206) throw IllegalStateException("HTTP $code for ${conn.url}")
                break
            }
            val resumed = conn.responseCode == 206
            val start = if (resumed) have else 0L
            val length = conn.contentLengthLong
            val total = if (length >= 0) start + length else -1L
            var done = start
            onProgress(done, total)
            java.io.FileOutputStream(file, resumed).use { out ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
            }
            if (total >= 0 && done < total) throw java.io.IOException("connection closed at $done of $total bytes")
            return true
        } finally {
            conn.disconnect()
        }
    }

    private fun unzip(zipFile: File, into: File) {
        val root = into.canonicalPath + File.separator
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(into, entry.name)
                if (!out.canonicalPath.startsWith(root)) throw SecurityException("bad entry ${entry.name}")
                if (entry.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                out.outputStream().use { zip.copyTo(it) }
            }
        }
    }
}
