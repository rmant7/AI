package ai.localstudio.app.travel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PmtilesExtractTest {

    private fun reader(file: File): (Long, Int) -> ByteArray = { off, len ->
        RandomAccessFile(file, "r").use { rf ->
            val n = minOf(len.toLong(), rf.length() - off).toInt()
            ByteArray(n).also { rf.seek(off); rf.readFully(it) }
        }
    }

    /** Every tile of a PMTiles file, id -> bytes, read the plain way (root, then leaves). */
    private fun allTiles(file: File): Map<Long, ByteArray> {
        val read = reader(file)
        val head = ByteBuffer.wrap(read(0, 127)).order(ByteOrder.LITTLE_ENDIAN)
        val rootOff = head.getLong(8); val rootLen = head.getLong(16)
        val leafOff = head.getLong(40); val dataOff = head.getLong(56)
        val out = HashMap<Long, ByteArray>()
        fun walk(entries: List<PmtilesExtract.Entry>) {
            for (e in entries) {
                if (e.runLength == 0) {
                    walk(PmtilesExtract.decodeDirectory(PmtilesExtract.gunzip(read(leafOff + e.offset, e.length))))
                } else {
                    val bytes = read(dataOff + e.offset, e.length)
                    for (k in 0 until e.runLength) out[e.tileId + k] = bytes
                }
            }
        }
        walk(PmtilesExtract.decodeDirectory(PmtilesExtract.gunzip(read(rootOff, rootLen.toInt()))))
        return out
    }

    @Test
    fun cutsAnAreaOutOfTheWorldMapTileForTile() {
        val world = File("src/main/assets/world/world.pmtiles")
        val source = allTiles(world)
        val ex = PmtilesExtract("file", reader(world))
        val bbox = listOf(-10.0, 35.0, 30.0, 60.0) // most of Europe
        val plan = ex.plan(bbox, maxZoom = 15)
        assertTrue(plan.tiles.isNotEmpty())
        val out = File.createTempFile("area", ".pmtiles")
        ex.write(plan, out, onProgress = { _, _ -> })
        val cut = allTiles(out)
        assertEquals(plan.tiles.size, cut.size)
        for ((id, _) in plan.tiles) assertArrayEquals("tile $id", source.getValue(id), cut.getValue(id))
        // Nothing outside the area.
        val inside = PmtilesExtract.tileIds(bbox, plan.maxZoom).toSet()
        assertTrue(cut.keys.all { it in inside })
        out.delete()
    }

    @Test
    fun manyEntriesGoToLeafDirectories() {
        val entries = List(200_000) { PmtilesExtract.Entry(it.toLong() * 3, it.toLong() * 1000, 1000 - it % 7, 1 + it % 2) }
        val (root, leaves) = PmtilesExtract.directories(entries)
        assertTrue(root.size <= 16_384 - 127)
        assertTrue(leaves.isNotEmpty())
        val back = PmtilesExtract.decodeDirectory(PmtilesExtract.gunzip(root)).flatMap { leaf ->
            PmtilesExtract.decodeDirectory(PmtilesExtract.gunzip(leaves.copyOfRange(leaf.offset.toInt(), (leaf.offset + leaf.length).toInt())))
        }
        assertEquals(entries, back)
    }

    @Test
    fun tileIdsFollowTheSpec() {
        assertEquals(0L, PmtilesExtract.zxyToTileId(0, 0, 0))
        assertEquals(1L, PmtilesExtract.zxyToTileId(1, 0, 0))
        assertEquals(2L, PmtilesExtract.zxyToTileId(1, 0, 1))
        assertEquals(3L, PmtilesExtract.zxyToTileId(1, 1, 1))
        assertEquals(4L, PmtilesExtract.zxyToTileId(1, 1, 0))
        assertEquals(5L, PmtilesExtract.zxyToTileId(2, 0, 0))
    }
}
