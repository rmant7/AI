package ai.localstudio.app.travel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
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

    /** "Chișinău" -> "chisinau", "Cluj-Napoca" -> "cluj-napoca": the same rule as scripts/osm_city_pack.py. */
    fun slug(city: String): String = CityCatalog.fold(city.trim()).replace(Regex("[^a-z0-9]+"), "-").trim('-')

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
        val version: Int = 1,
        val city: String = "",
        val country: String = "",
        /** When the places were taken from OpenStreetMap, "2026-12-19". */
        val built: String = "",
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

    private val areaNames = HashMap<String, String>()

    /**
     * Every map on the phone by its name ("Sochi", "Cairo"), the five guide cities' packs and the areas
     * downloaded from the map alike, read from the folders themselves: the Offline maps page and the
     * chat must not depend on the name being in a city list.
     */
    @Synchronized
    fun installedAreas(context: Context): List<String> {
        val root = dir(context, "x").parentFile ?: return emptyList()
        return root.listFiles().orEmpty().filter { it.isDirectory && File(it, "map.pmtiles").isFile && File(it, "places.json").isFile }
            .map { folder ->
                areaNames.getOrPut(folder.name) {
                    val head = File(folder, "places.json").inputStream().use { input ->
                        val buf = ByteArray(2000)
                        String(buf, 0, input.read(buf).coerceAtLeast(0), Charsets.UTF_8)
                    }
                    Regex("\"city\"\\s*:\\s*\"([^\"]+)\"").find(head)?.groupValues?.get(1)?.takeIf { slug(it) == folder.name }
                        ?: folder.name.split('-').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
                }
            }.sorted()
    }

    /** The pack's map area (west, south, east, north), null when the pack is not downloaded. */
    fun bbox(context: Context, city: String): List<Double>? {
        val file = File(dir(context, city), "places.json")
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(PlacesFile.serializer(), file.readText(Charsets.UTF_8)).bbox }
            .getOrNull()?.takeIf { it.size == 4 }
    }

    /** The day the pack's places were taken from OpenStreetMap ("2026-12-19"), null when unknown or not downloaded. */
    fun builtDate(context: Context, city: String): String? {
        val file = File(dir(context, city), "places.json")
        if (!file.isFile) return null
        // The field sits near the top: no need to parse the whole file for it.
        val head = file.inputStream().use { input ->
            val buf = ByteArray(2000)
            String(buf, 0, input.read(buf).coerceAtLeast(0), Charsets.UTF_8)
        }
        return Regex("\"built\"\\s*:\\s*\"([^\"]+)\"").find(head)?.groupValues?.get(1)
    }

    private const val VERSION_FILE = "pack.version"

    /** The version (Hugging Face's file hash) of the pack on the phone, null for packs from before it was kept. */
    fun installedVersion(context: Context, city: String): String? =
        File(dir(context, city), VERSION_FILE).takeIf { it.isFile }?.readText()?.trim()?.ifEmpty { null }

    /** The version of the pack online, null when it cannot be asked (no internet). Blocking: call off the main thread. */
    fun onlineVersion(city: String): String? = runCatching {
        val conn = URL(BASE_URL + slug(city) + ".zip").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "HEAD"
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "LocalAiStudio/0.1 (Android)")
            conn.responseCode
            (conn.getHeaderField("X-Linked-ETag") ?: conn.getHeaderField("ETag"))?.trim('"', ' ', 'W', '/')
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /** One city's download as the map screen shows it. */
    data class Job(
        val city: String,
        val done: Long = 0,
        val total: Long = -1,
        /** No internet right now: it goes on by itself when the connection is back. */
        val waiting: Boolean = false,
        val error: String? = null,
        val finished: Boolean = false,
        /** For an area: what it is doing, [PHASE_PLACES], [PHASE_MAP] or [PHASE_FONTS]; null for a ready-made pack. */
        val phase: String? = null,
    ) {
        val running: Boolean get() = !finished && error == null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _jobs = MutableStateFlow<Map<String, Job>>(emptyMap())

    /**
     * Downloads in progress or just ended, by slug. They run on their own, not
     * tied to the screen, so leaving the map screen and coming back shows the
     * same download instead of starting a second one into the same file.
     */
    val jobs: StateFlow<Map<String, Job>> = _jobs

    private fun update(key: String, change: (Job) -> Job) {
        synchronized(_jobs) {
            val now = _jobs.value[key] ?: return
            _jobs.value = _jobs.value + (key to change(now))
        }
    }

    /** Starts [city]'s download unless it is already running. [log] gets one line when it ends. */
    fun start(context: Context, city: String, log: (String) -> Unit) {
        val app = context.applicationContext
        val key = slug(city)
        synchronized(_jobs) {
            if (_jobs.value[key]?.running == true) return
            _jobs.value = _jobs.value + (key to Job(city))
        }
        scope.launch {
            runCatching {
                download(app, city, onWaiting = { w -> update(key) { it.copy(waiting = w) } }) { done, total ->
                    update(key) { it.copy(done = done, total = total, waiting = false) }
                }
            }.onSuccess {
                log("$city: pack ready, ${sizeOnDisk(app, city)} bytes")
                update(key) { it.copy(finished = true, waiting = false) }
            }.onFailure { e ->
                log("$city: download failed: ${e.javaClass.simpleName}: ${e.message}")
                update(key) { it.copy(error = e.message ?: e.javaClass.simpleName, waiting = false) }
            }
        }
    }

    const val PHASE_PLACES = "places"
    const val PHASE_MAP = "map"
    const val PHASE_FONTS = "fonts"

    /** The world map to cut areas from (the newest Protomaps build), made once: its directories stay cached. */
    @Volatile private var world: PmtilesExtract? = null

    /** Blocking: asks for the newest build the first time. */
    fun world(): PmtilesExtract = world ?: synchronized(this) {
        world ?: PmtilesExtract(PmtilesExtract.latestBuildUrl()).also { world = it }
    }

    /** The biggest area offered, in km on its longer side: past that the places would not come back from OpenStreetMap. */
    const val AREA_MAX_KM = 80.0

    /** An area's width and height in km. */
    fun areaKm(bbox: List<Double>): Pair<Double, Double> {
        val (w, s, e, n) = bbox
        val midLat = Math.toRadians((s + n) / 2)
        return (e - w) * 111.32 * Math.cos(midLat) to (n - s) * 110.57
    }

    /**
     * Starts downloading the area [bbox] (west, south, east, north) as the pack of [city], like a
     * ready-made pack but cut on the phone: its places from OpenStreetMap first (the step that
     * can fail when the server is busy, before the big part), then its map from the world map.
     */
    fun startArea(context: Context, city: String, country: String, bbox: List<Double>, log: (String) -> Unit) {
        val app = context.applicationContext
        val key = slug(city)
        synchronized(_jobs) {
            if (_jobs.value[key]?.running == true) return
            _jobs.value = _jobs.value + (key to Job(city, phase = PHASE_PLACES))
        }
        scope.launch {
            runCatching {
                downloadArea(app, city, country, bbox,
                    onPhase = { p -> update(key) { it.copy(phase = p, done = 0, total = -1) } },
                    onWaiting = { w -> update(key) { it.copy(waiting = w) } },
                ) { done, total -> update(key) { it.copy(done = done, total = total, waiting = false) } }
            }.onSuccess {
                log("$city: area ready, ${sizeOnDisk(app, city)} bytes, bbox $bbox")
                update(key) { it.copy(finished = true, waiting = false) }
            }.onFailure { e ->
                log("$city: area download failed: ${e.javaClass.simpleName}: ${e.message}")
                update(key) { it.copy(error = e.message ?: e.javaClass.simpleName, waiting = false) }
            }
        }
    }

    private const val FONT_URL = "https://raw.githubusercontent.com/protomaps/basemaps-assets/main/fonts/Noto%20Sans%20Regular/"
    private val FONT_RANGES = listOf("0-255", "256-511", "512-767", "768-1023", "1024-1279", "1280-1535", "3328-3583", "7680-7935", "8192-8447", "8448-8703")

    private fun downloadArea(
        context: Context, city: String, country: String, bbox: List<Double>,
        onPhase: (String) -> Unit, onWaiting: (Boolean) -> Unit, onProgress: (Long, Long) -> Unit,
    ) {
        val target = dir(context, city)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.part")
        tmp.deleteRecursively()
        tmp.mkdirs()
        try {
            val data = retrying(context, onWaiting) { OsmPlaces.fetch(bbox) }
            val venues = OsmPlaces.venues(data, city, country)
            val built = java.time.LocalDate.now().toString()
            File(tmp, "places.json").writeText(json.encodeToString(PlacesFile.serializer(), PlacesFile(
                city = city, country = country, built = built, attribution = "(c) OpenStreetMap contributors, ODbL",
                bbox = bbox, venues = venues,
            )), Charsets.UTF_8)

            onPhase(PHASE_MAP)
            val world = retrying(context, onWaiting) { world() }
            val plan = retrying(context, onWaiting) { world.plan(bbox) }
            world.write(plan, File(tmp, "map.pmtiles"), onProgress) { off, len -> retrying(context, onWaiting) { world.read(off, len) } }

            onPhase(PHASE_FONTS)
            val fonts = File(tmp, "fonts/$FONT")
            fonts.mkdirs()
            val have = target.parentFile?.listFiles()?.map { File(it, "fonts/$FONT") }
                ?.firstOrNull { f -> FONT_RANGES.all { File(f, "$it.pbf").isFile } }
            for (r in FONT_RANGES) {
                val out = File(fonts, "$r.pbf")
                val local = have?.let { File(it, "$r.pbf") }
                if (local != null) local.copyTo(out, overwrite = true)
                else retrying(context, onWaiting) { out.writeBytes(URL(FONT_URL + "$r.pbf").readBytes()) }
            }
            target.deleteRecursively()
            if (!tmp.renameTo(target)) throw IllegalStateException("could not move the area into place")
            cachedPlaces.remove(slug(city))
        } catch (e: Exception) {
            tmp.deleteRecursively()
            throw e
        }
    }

    /** Runs [block], again after a dropped connection, and after waiting for the internet to come back. */
    private fun <T> retrying(context: Context, onWaiting: (Boolean) -> Unit, block: () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: java.io.IOException) {
                if (!online(context)) {
                    onWaiting(true)
                    val deadline = System.currentTimeMillis() + OFFLINE_WAIT_MS
                    while (!online(context) && System.currentTimeMillis() < deadline) Thread.sleep(1_000)
                    onWaiting(false)
                    if (!online(context)) throw java.io.IOException("no internet connection for 15 minutes")
                    continue
                }
                if (++attempt >= ATTEMPTS) throw e
                Thread.sleep(minOf(1_000L * (1L shl minOf(attempt, 5)), 30_000L))
            }
        }
    }

    /** Drops an ended download from [jobs] once the screen has shown it. */
    fun forget(city: String) {
        synchronized(_jobs) {
            val key = slug(city)
            if (_jobs.value[key]?.running == false) _jobs.value = _jobs.value - key
        }
    }

    /**
     * Downloads and unpacks [city]'s pack (blocking: call off the main thread).
     * [onProgress] gets bytes done and the total (-1 when the server does not say).
     *
     * The zip is first saved to `<slug>.zip.part`. When the connection drops
     * (a VPN or a mobile network switching, "connection abort", a timeout) it
     * waits a little and goes on from the byte it reached, like the model
     * downloads do. With no internet at all it waits for the connection to
     * come back ([onWaiting] true meanwhile), up to 15 minutes, and goes on
     * at once. A later tap on Download also goes on from there. Only a
     * whole zip is unpacked, into a temporary folder first, so a broken
     * download never leaves half a pack.
     */
    fun download(context: Context, city: String, onWaiting: (Boolean) -> Unit = {}, onProgress: (Long, Long) -> Unit) {
        val target = dir(context, city)
        target.parentFile?.mkdirs()
        val zip = File(target.parentFile, "${target.name}.zip.part")
        // A half-downloaded zip of an older version must not be continued with the new one's bytes.
        val online = onlineVersion(city)
        val partVersion = File(target.parentFile, "${target.name}.zip.version")
        if (zip.isFile && online != null && partVersion.isFile && partVersion.readText().trim() != online) zip.delete()
        online?.let { partVersion.writeText(it) }
        fetch(context, BASE_URL + slug(city) + ".zip", zip, onWaiting, onProgress)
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
        partVersion.takeIf { it.isFile }?.copyTo(File(tmp, VERSION_FILE), overwrite = true)
        target.deleteRecursively()
        if (!tmp.renameTo(target)) throw IllegalStateException("could not move the pack into place")
        zip.delete()
        partVersion.delete()
        cachedPlaces.remove(slug(city))
    }

    private const val ATTEMPTS = 8
    private const val OFFLINE_WAIT_MS = 15 * 60_000L

    private fun online(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Saves [url] into [file], resuming from [file]'s length. A dropped
     * connection is tried again; with no internet at all it waits for it to
     * come back instead of using up its tries.
     */
    private fun fetch(context: Context, url: String, file: File, onWaiting: (Boolean) -> Unit, onProgress: (Long, Long) -> Unit) {
        var lastError: Exception? = null
        var attempt = 0
        while (true) {
            val before = file.length()
            try {
                if (fetchOnce(url, file, onProgress)) return
            } catch (e: java.io.IOException) {
                lastError = e
            }
            if (!online(context)) {
                onWaiting(true)
                val deadline = System.currentTimeMillis() + OFFLINE_WAIT_MS
                while (!online(context) && System.currentTimeMillis() < deadline) Thread.sleep(1_000)
                onWaiting(false)
                if (!online(context)) throw java.io.IOException("no internet connection for 15 minutes")
                continue
            }
            // Bytes arrived: the network works, so this does not use up a try.
            if (file.length() > before) attempt = 0 else attempt++
            if (attempt >= ATTEMPTS) throw lastError ?: java.io.IOException("download did not finish")
            Thread.sleep(minOf(1_000L * (1L shl minOf(attempt, 5)), 30_000L))
        }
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
                conn.readTimeout = 20_000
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
