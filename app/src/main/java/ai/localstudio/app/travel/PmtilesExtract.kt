package ai.localstudio.app.travel

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

/**
 * Cuts any area out of the world map, on the phone: what `pmtiles extract` does on a PC.
 * The world map is one PMTiles v3 file (the Protomaps daily OpenStreetMap build, about
 * 120 GB) that answers HTTP range requests, so only the area's tiles are fetched: first
 * the directories that say where they are (which also gives the exact size before
 * anything big is downloaded), then the tiles, then a small PMTiles file of the area
 * is written that the map reads offline. Format: github.com/protomaps/PMTiles/blob/main/spec/v3/spec.md
 */
class PmtilesExtract(val url: String, private val reader: ((Long, Int) -> ByteArray)? = null) {

    data class Entry(val tileId: Long, val offset: Long, val length: Int, val runLength: Int)

    private class Header(b: ByteArray) {
        private val buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        init {
            require(String(b, 0, 7, Charsets.US_ASCII) == "PMTiles" && b[7].toInt() == 3) { "not a PMTiles v3 file" }
        }
        val rootOffset = buf.getLong(8)
        val rootLength = buf.getLong(16)
        val metadataOffset = buf.getLong(24)
        val metadataLength = buf.getLong(32)
        val leafOffset = buf.getLong(40)
        val dataOffset = buf.getLong(56)
        val internalCompression = b[97].toInt()
        val tileCompression = b[98]
        val tileType = b[99]
        val maxZoom = b[101].toInt()
    }

    /** What an area needs: each of its tiles' place in the world file, and the size to download. */
    class Plan(
        val bbox: List<Double>,
        val maxZoom: Int,
        /** Tile id -> (offset in the world file's tile data, length), by tile id. */
        val tiles: List<Pair<Long, Pair<Long, Int>>>,
    ) {
        /** Bytes of tile data to fetch: a tile repeated in the area (open sea) counts once. */
        val bytes: Long = tiles.map { it.second }.distinct().sumOf { it.second.toLong() }
    }

    private var header: Header? = null
    private var root: List<Entry>? = null
    private var metadata: ByteArray? = null
    /** Leaf directories already read, by offset: moving the frame a little does not fetch them again. */
    private val leaves = object : LinkedHashMap<Long, List<Entry>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<Entry>>?) = size > 400
    }

    @Synchronized
    private fun open(): Header {
        header?.let { return it }
        val head = read(0, 16_384)
        val h = Header(head)
        require(h.internalCompression == GZIP) { "unexpected directory compression ${h.internalCompression}" }
        root = decodeDirectory(gunzip(head.copyOfRange(h.rootOffset.toInt(), (h.rootOffset + h.rootLength).toInt())))
        metadata = read(h.metadataOffset, h.metadataLength.toInt())
        header = h
        return h
    }

    /** Where every tile of [bbox] (west, south, east, north) is, zoom 0 to [maxZoom]. Blocking: reads directories over the network. */
    fun plan(bbox: List<Double>, maxZoom: Int = 15): Plan {
        val h = open()
        val top = minOf(maxZoom, h.maxZoom)
        val wanted = tileIds(bbox, top)
        val found = HashMap<Long, Pair<Long, Int>>(wanted.size * 2)
        collect(root!!, wanted, Long.MAX_VALUE, h, found, depth = 0)
        val tiles = wanted.filter { it in found }.map { it to found.getValue(it) }
        return Plan(bbox, top, tiles)
    }

    /** Finds [wanted] (sorted) in [dir]; [end] is where the directory's last entry stops covering. */
    private fun collect(dir: List<Entry>, wanted: LongArray, end: Long, h: Header, out: HashMap<Long, Pair<Long, Int>>, depth: Int) {
        require(depth < 4) { "directory too deep" }
        val needLeaves = ArrayList<Pair<Entry, Long>>()
        for (i in dir.indices) {
            val e = dir[i]
            val stop = if (e.runLength > 0) e.tileId + e.runLength else dir.getOrNull(i + 1)?.tileId ?: end
            var k = lowerBound(wanted, e.tileId)
            if (k >= wanted.size || wanted[k] >= stop) continue
            if (e.runLength > 0) {
                while (k < wanted.size && wanted[k] < stop) { out[wanted[k]] = e.offset to e.length; k++ }
            } else {
                needLeaves += e to stop
            }
        }
        val missing = synchronized(leaves) { needLeaves.filter { leaves[it.first.offset] == null }.map { it.first } }
        // Neighbouring leaves are read in one request.
        for (group in groupRanges(missing.map { it.offset to it.length }, gap = 0, max = 2_000_000)) {
            val bytes = read(h.leafOffset + group.first, (group.second - group.first).toInt())
            for (leaf in missing.filter { it.offset >= group.first && it.offset + it.length <= group.second }) {
                val start = (leaf.offset - group.first).toInt()
                val entries = decodeDirectory(gunzip(bytes.copyOfRange(start, start + leaf.length)))
                synchronized(leaves) { leaves[leaf.offset] = entries }
            }
        }
        for ((leaf, stop) in needLeaves) {
            val entries = synchronized(leaves) { leaves[leaf.offset] } ?: error("leaf directory not read")
            collect(entries, wanted, stop, h, out, depth + 1)
        }
    }

    /**
     * Downloads [plan]'s tiles and writes the area's map to [out] (blocking).
     * [onProgress] gets bytes fetched so far and the total. [fetch] reads one range of the world
     * file, so the caller can retry and wait for the network as it likes.
     */
    fun write(plan: Plan, out: File, onProgress: (Long, Long) -> Unit, fetch: (Long, Int) -> ByteArray = ::read) {
        val h = open()
        // The distinct tile contents, in the world file's order: neighbours come in one request.
        val contents = plan.tiles.map { it.second }.distinct().sortedBy { it.first }
        val groups = groupRanges(contents.map { it.first to it.second }, gap = 32_768, max = 4_000_000)
        val total = groups.sumOf { it.second - it.first }
        val raw = File(out.parentFile, out.name + ".raw")
        val where = HashMap<Long, Long>(contents.size * 2) // world offset -> position in raw
        var done = 0L
        RandomAccessFile(raw, "rw").use { rf ->
            rf.setLength(0)
            var ci = 0
            for (g in groups) {
                val bytes = fetch(h.dataOffset + g.first, (g.second - g.first).toInt())
                val base = rf.filePointer
                rf.write(bytes)
                while (ci < contents.size && contents[ci].first < g.second) {
                    where[contents[ci].first] = base + (contents[ci].first - g.first)
                    ci++
                }
                done += bytes.size
                onProgress(done, total)
            }
        }
        // Tile data in tile id order (a "clustered" file), each distinct content once.
        val data = File(out.parentFile, out.name + ".data")
        val entries = ArrayList<Entry>()
        val newOffset = HashMap<Long, Long>(contents.size * 2)
        var contentsWritten = 0
        RandomAccessFile(raw, "r").use { rf ->
            data.outputStream().buffered(1 shl 16).use { os ->
                var pos = 0L
                for ((id, c) in plan.tiles) {
                    val off = newOffset[c.first] ?: run {
                        val buf = ByteArray(c.second)
                        rf.seek(where.getValue(c.first))
                        rf.readFully(buf)
                        os.write(buf)
                        val at = pos
                        pos += c.second
                        newOffset[c.first] = at
                        contentsWritten++
                        at
                    }
                    val last = entries.lastOrNull()
                    if (last != null && last.offset == off && last.tileId + last.runLength == id) {
                        entries[entries.size - 1] = last.copy(runLength = last.runLength + 1)
                    } else {
                        entries += Entry(id, off, c.second, 1)
                    }
                }
            }
        }
        raw.delete()
        val (rootDir, leafDirs) = directories(entries)
        val meta = metadata!!
        val headerBytes = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
        headerBytes.put("PMTiles".toByteArray(Charsets.US_ASCII)).put(3)
        val rootOff = HEADER.toLong()
        val metaOff = rootOff + rootDir.size
        val leafOff = metaOff + meta.size
        val dataOff = leafOff + leafDirs.size
        headerBytes.putLong(rootOff).putLong(rootDir.size.toLong())
            .putLong(metaOff).putLong(meta.size.toLong())
            .putLong(leafOff).putLong(leafDirs.size.toLong())
            .putLong(dataOff).putLong(data.length())
            .putLong(entries.sumOf { it.runLength.toLong() }).putLong(entries.size.toLong()).putLong(contentsWritten.toLong())
            .put(1).put(GZIP.toByte()).put(h.tileCompression).put(h.tileType)
            .put(0).put(plan.maxZoom.toByte())
        val (w, s, e, n) = plan.bbox
        headerBytes.putInt(e7(w)).putInt(e7(s)).putInt(e7(e)).putInt(e7(n))
            .put(minOf(plan.maxZoom, 12).toByte()).putInt(e7((w + e) / 2)).putInt(e7((s + n) / 2))
        val tmp = File(out.parentFile, out.name + ".part")
        tmp.outputStream().buffered(1 shl 16).use { os ->
            os.write(headerBytes.array())
            os.write(rootDir)
            os.write(meta)
            os.write(leafDirs)
            data.inputStream().use { it.copyTo(os, 1 shl 16) }
        }
        data.delete()
        if (out.exists()) out.delete()
        if (!tmp.renameTo(out)) error("could not move the map into place")
    }

    /** One range of the world file (blocking). */
    fun read(offset: Long, length: Int): ByteArray {
        reader?.let { return it(offset, length) }
        var conn = URL(url).openConnection() as HttpURLConnection
        var hops = 0
        try {
            while (true) {
                conn.connectTimeout = 30_000
                conn.readTimeout = 30_000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", "LocalAiStudio/0.1 (Android)")
                conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("Range", "bytes=$offset-${offset + length - 1}")
                val code = conn.responseCode
                if (code in 300..399 && hops < 5) {
                    val next = URL(conn.url, conn.getHeaderField("Location"))
                    conn.disconnect()
                    conn = next.openConnection() as HttpURLConnection
                    hops++
                    continue
                }
                if (code != 206) throw java.io.IOException("HTTP $code for a range of the world map")
                break
            }
            val out = ByteArray(length)
            conn.inputStream.use { input ->
                var n = 0
                while (n < length) {
                    val r = input.read(out, n, length - n)
                    if (r < 0) throw java.io.IOException("connection closed at $n of $length bytes")
                    n += r
                }
            }
            return out
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val HEADER = 127
        private const val GZIP = 2
        private const val ROOT_MAX = 16_384 - HEADER

        /** The newest Protomaps daily build of the world map (blocking). */
        fun latestBuildUrl(): String {
            val conn = URL("https://build-metadata.protomaps.dev/builds.json").openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                conn.setRequestProperty("User-Agent", "LocalAiStudio/0.1 (Android)")
                val builds = org.json.JSONArray(conn.inputStream.bufferedReader().use { it.readText() })
                return "https://build.protomaps.com/" + builds.getJSONObject(builds.length() - 1).getString("key")
            } finally {
                conn.disconnect()
            }
        }

        private fun e7(deg: Double): Int = Math.round(deg * 1e7).toInt()

        /** Every tile id over [bbox] from zoom 0 to [maxZoom], sorted. */
        fun tileIds(bbox: List<Double>, maxZoom: Int): LongArray {
            val (w, s, e, n) = bbox
            val out = ArrayList<Long>()
            for (z in 0..maxZoom) {
                val x0 = lonToX(w, z); val x1 = lonToX(e, z)
                val y0 = latToY(n, z); val y1 = latToY(s, z)
                for (x in x0..x1) for (y in y0..y1) out += zxyToTileId(z, x, y)
            }
            return out.toLongArray().also { it.sort() }
        }

        fun lonToX(lon: Double, z: Int): Long {
            val n = 1L shl z
            return floor((lon + 180.0) / 360.0 * n).toLong().coerceIn(0, n - 1)
        }

        fun latToY(lat: Double, z: Int): Long {
            val n = 1L shl z
            val r = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
            return floor((1.0 - ln(tan(r) + 1.0 / kotlin.math.cos(r)) / PI) / 2.0 * n).toLong().coerceIn(0, n - 1)
        }

        /** PMTiles' tile id: tiles of lower zooms first, then along a Hilbert curve. */
        fun zxyToTileId(z: Int, x: Long, y: Long): Long {
            if (z == 0) return 0
            val acc = ((1L shl (2 * z)) - 1) / 3
            var tx = x
            var ty = y
            var d = 0L
            var s = (1L shl z) / 2
            while (s > 0) {
                val rx = if (tx and s > 0) 1L else 0L
                val ry = if (ty and s > 0) 1L else 0L
                d += s * s * ((3 * rx) xor ry)
                if (ry == 0L) {
                    if (rx == 1L) { tx = s - 1 - tx; ty = s - 1 - ty }
                    val t = tx; tx = ty; ty = t
                }
                s /= 2
            }
            return acc + d
        }

        private fun lowerBound(a: LongArray, v: Long): Int {
            var lo = 0; var hi = a.size
            while (lo < hi) { val mid = (lo + hi) ushr 1; if (a[mid] < v) lo = mid + 1 else hi = mid }
            return lo
        }

        /** Ranges (offset, length) sorted and joined when less than [gap] apart, each join at most [max] bytes: (start, end) pairs. */
        fun groupRanges(ranges: List<Pair<Long, Int>>, gap: Long, max: Long): List<Pair<Long, Long>> {
            val out = ArrayList<Pair<Long, Long>>()
            for ((off, len) in ranges.sortedBy { it.first }) {
                val last = out.lastOrNull()
                val end = off + len
                if (last != null && off <= last.second + gap && end - last.first <= max) {
                    out[out.size - 1] = last.first to maxOf(last.second, end)
                } else {
                    out += off to end
                }
            }
            return out
        }

        fun gunzip(b: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(b)).use { it.readBytes() }

        fun gzip(b: ByteArray): ByteArray = ByteArrayOutputStream().also { bo -> GZIPOutputStream(bo).use { it.write(b) } }.toByteArray()

        fun decodeDirectory(b: ByteArray): List<Entry> {
            var p = 0
            fun varint(): Long {
                var r = 0L; var shift = 0
                while (true) {
                    val c = b[p++].toInt() and 0xff
                    r = r or ((c and 0x7f).toLong() shl shift)
                    if (c < 0x80) return r
                    shift += 7
                }
            }
            val n = varint().toInt()
            val ids = LongArray(n); var last = 0L
            for (i in 0 until n) { last += varint(); ids[i] = last }
            val runs = IntArray(n) { varint().toInt() }
            val lens = IntArray(n) { varint().toInt() }
            val offs = LongArray(n)
            for (i in 0 until n) {
                val v = varint()
                offs[i] = if (v == 0L && i > 0) offs[i - 1] + lens[i - 1] else v - 1
            }
            return List(n) { Entry(ids[it], offs[it], lens[it], runs[it]) }
        }

        fun encodeDirectory(entries: List<Entry>): ByteArray {
            val o = ByteArrayOutputStream()
            fun varint(v: Long) {
                var x = v
                while (x >= 0x80) { o.write(((x and 0x7f) or 0x80).toInt()); x = x ushr 7 }
                o.write(x.toInt())
            }
            varint(entries.size.toLong())
            var last = 0L
            for (e in entries) { varint(e.tileId - last); last = e.tileId }
            for (e in entries) varint(e.runLength.toLong())
            for (e in entries) varint(e.length.toLong())
            for (i in entries.indices) {
                val e = entries[i]
                if (i > 0 && e.offset == entries[i - 1].offset + entries[i - 1].length) varint(0) else varint(e.offset + 1)
            }
            return o.toByteArray()
        }

        /** Root directory and leaf directories (gzipped), the root small enough to sit in the file's first 16 KB. */
        fun directories(entries: List<Entry>): Pair<ByteArray, ByteArray> {
            val whole = gzip(encodeDirectory(entries))
            if (whole.size <= ROOT_MAX) return whole to ByteArray(0)
            var leafSize = 4096
            while (true) {
                val leafBytes = ByteArrayOutputStream()
                val rootEntries = ArrayList<Entry>()
                for (chunk in entries.chunked(leafSize)) {
                    val b = gzip(encodeDirectory(chunk))
                    rootEntries += Entry(chunk[0].tileId, leafBytes.size().toLong(), b.size, 0)
                    leafBytes.write(b)
                }
                val root = gzip(encodeDirectory(rootEntries))
                if (root.size <= ROOT_MAX) return root to leafBytes.toByteArray()
                leafSize *= 2
            }
        }
    }
}
