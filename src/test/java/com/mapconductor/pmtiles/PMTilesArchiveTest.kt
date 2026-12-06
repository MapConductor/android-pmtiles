package com.mapconductor.pmtiles

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

class PMTilesArchiveTest {
    @Test
    fun tileIdsFollowTheSpec() {
        // The values the reference implementation's tests use.
        assertEquals(0L, PMTilesArchive.zxyToTileId(0, 0, 0))
        assertEquals(1L, PMTilesArchive.zxyToTileId(1, 0, 0))
        assertEquals(2L, PMTilesArchive.zxyToTileId(1, 0, 1))
        assertEquals(3L, PMTilesArchive.zxyToTileId(1, 1, 1))
        assertEquals(4L, PMTilesArchive.zxyToTileId(1, 1, 0))
        assertEquals(5L, PMTilesArchive.zxyToTileId(2, 0, 0))
        assertEquals(19078479L, PMTilesArchive.zxyToTileId(12, 3423, 1763))
    }

    @Test
    fun tileIdsAtTheDeepestZoomDoNotOverflow() {
        val max = (1 shl 26) - 1
        val first = PMTilesArchive.zxyToTileId(26, 0, 0)
        val last = PMTilesArchive.zxyToTileId(26, max, 0)
        assertEquals(((1L shl 52) - 1) / 3, first)
        assertEquals(first + (1L shl 52) - 1, last)
    }

    @Test
    fun directoryEntriesDecodeWithRunsAndContiguousOffsets() {
        // Three entries: ids 0, 1, 10; runs 1, 1, 0 (a leaf); lengths 10, 20, 30;
        // the second offset written as 0 = "right after the previous one".
        val bytes =
            varints(
                3,
                0, 1, 9,
                1, 1, 0,
                10, 20, 30,
                1, 0, 101,
            )
        val directory = Directory.parse(bytes)
        assertEquals(3, directory.size)
        val second = directory.find(1)!!
        assertEquals(10L, second.offset)
        assertEquals(20, second.length)
        assertNull(directory.find(2)) // past the run of id 1
        val leaf = directory.find(50)!! // after the leaf entry: it may hold the id
        assertEquals(0, leaf.runLength)
        assertEquals(100L, leaf.offset)
    }

    @Test
    fun runLengthCoversFollowingIds() {
        val directory = Directory.parse(varints(1, 5, 3, 7, 1))
        assertEquals(0L, directory.find(7)!!.offset)
        assertNull(directory.find(8))
        assertNull(directory.find(4))
    }

    @Test
    fun outOfRangeTilesAreNull() {
        val archive = fixture() ?: return
        assertNull(archive.getTile(-1, 0, 0))
        assertNull(archive.getTile(1, 2, 0))
        assertNull(archive.getTile(archive.header.maxZoom + 1, 0, 0))
    }

    /**
     * Every tile of a real archive against the same data from its MBTiles
     * twin. Runs when `-Dpmtiles.fixture=<dir>` names a directory holding
     * `school.pmtiles` and `school-expected.txt` (lines of `z/x/y md5`).
     */
    @Test
    fun everyTileMatchesTheMbtilesTwin() {
        val archive = fixture() ?: return
        val expected = File(fixtureDir()!!, "school-expected.txt").readLines()
        val md5 = MessageDigest.getInstance("MD5")
        val expectedIds = HashSet<String>()
        for (line in expected) {
            val (zxy, hash) = line.split(" ")
            expectedIds += zxy
            val (z, x, y) = zxy.split("/").map { it.toInt() }
            val tile = archive.getTile(z, x, y) ?: throw AssertionError("missing $zxy")
            val actual = md5.digest(tile).joinToString("") { "%02x".format(it) }
            assertEquals(zxy, hash, actual)
        }
        // And nothing where the twin has nothing, at the zooms it covers.
        for (z in 0..minOf(archive.header.maxZoom, 6)) {
            for (x in 0 until (1 shl z)) {
                for (y in 0 until (1 shl z)) {
                    if ("$z/$x/$y" !in expectedIds) assertNull("$z/$x/$y", archive.getTile(z, x, y))
                }
            }
        }
    }

    @Test
    fun headerOfTheFixture() {
        val archive = fixture() ?: return
        val header = archive.header
        assertEquals(PMTilesTileType.MVT, header.tileType)
        assertEquals(PMTilesCompression.GZIP, header.tileCompression)
        assertEquals(0, header.minZoom)
        assertEquals(10, header.maxZoom)
        assertArrayEquals(byteArrayOf('{'.code.toByte()), archive.metadata().toByteArray().copyOf(1))
    }

    /**
     * A remote archive large enough to have leaf directories, read over HTTP
     * Range. Runs when `-Dpmtiles.remote=<url>` names one (a Protomaps
     * planet build, say).
     */
    @Test
    fun remoteArchiveReadsThroughLeafDirectories() {
        val url = System.getProperty("pmtiles.remote").orEmpty()
        assumeTrue("set -Dpmtiles.remote to run", url.isNotEmpty())
        PMTilesArchive.open(url).use { archive ->
            assert(archive.header.leafDirectoryLength > 0) { "the archive has no leaf directories" }
            // Tokyo Station at z14, and the world tile.
            val tile = archive.getTile(14, 14552, 6451) ?: throw AssertionError("no tile at Tokyo")
            assert(tile.size > 1000) { "suspiciously small tile: ${tile.size} bytes" }
            // Plain MVT after decompression: a protobuf field 3 (layer), wire type 2.
            assertEquals(0x1a, tile[0].toInt() and 0xff)
            assert(archive.getTile(0, 0, 0) != null)
        }
    }

    private fun fixtureDir(): File? = System.getProperty("pmtiles.fixture")?.let(::File)?.takeIf { it.isDirectory }

    private fun fixture(): PMTilesArchive? {
        val dir = fixtureDir()
        assumeTrue("set -Dpmtiles.fixture to run", dir != null)
        return PMTilesArchive.open(File(dir, "school.pmtiles").path)
    }

    private fun varints(vararg values: Long): ByteArray {
        val out = ByteArrayOutputStream()
        for (value in values) {
            var v = value
            while (v >= 0x80) {
                out.write(((v and 0x7f) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }
        return out.toByteArray()
    }

    private fun varints(vararg values: Int): ByteArray = varints(*values.map { it.toLong() }.toLongArray())
}
