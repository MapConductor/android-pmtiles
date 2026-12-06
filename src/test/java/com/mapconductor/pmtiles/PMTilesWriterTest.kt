package com.mapconductor.pmtiles

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlinx.coroutines.runBlocking

class PMTilesWriterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val world = PMTilesWriter.Bounds(west = -180.0, south = -85.0, east = 180.0, north = 85.0)

    @Test
    fun whatIsWrittenReadsBack() {
        val file = File(folder.root, "out.pmtiles")
        val writer = PMTilesWriter(file, PMTilesTileType.PNG, PMTilesCompression.NONE)
        // Out of order, and from more than one zoom.
        writer.addTile(1, 1, 0, byteArrayOf(4))
        writer.addTile(0, 0, 0, byteArrayOf(0))
        writer.addTile(1, 0, 1, byteArrayOf(2, 2))
        val header = writer.finish(0, 1, world, """{"name":"test"}""")
        assertEquals(PMTilesTileType.PNG, header.tileType)

        PMTilesArchive.open(file.path).use { archive ->
            assertEquals(header, archive.header)
            assertArrayEquals(byteArrayOf(0), archive.getTile(0, 0, 0))
            assertArrayEquals(byteArrayOf(2, 2), archive.getTile(1, 0, 1))
            assertArrayEquals(byteArrayOf(4), archive.getTile(1, 1, 0))
            assertNull(archive.getTile(1, 0, 0))
            assertEquals("""{"name":"test"}""", archive.metadata())
        }
        assertFalse("the scratch file is gone", File(folder.root, "out.pmtiles.tiles.tmp").exists())
    }

    @Test
    fun identicalTilesAreStoredOnceAndConsecutiveOnesBecomeARun() {
        val file = File(folder.root, "sea.pmtiles")
        val writer = PMTilesWriter(file, PMTilesTileType.PNG, PMTilesCompression.NONE)
        val sea = ByteArray(100) { 7 }
        for (x in 0 until 4) for (y in 0 until 4) writer.addTile(2, x, y, sea)
        val header = writer.finish(2, 2, world)
        assertEquals(16, header.addressedTilesCount)
        assertEquals(1, header.tileEntriesCount) // one run covers the zoom
        assertEquals(1, header.tileContentsCount)
        assertEquals(100, header.tileDataLength)
        PMTilesArchive.open(file.path).use { archive ->
            for (x in 0 until 4) for (y in 0 until 4) assertArrayEquals(sea, archive.getTile(2, x, y))
        }
    }

    @Test
    fun manyEntriesSpillIntoLeafDirectories() {
        val file = File(folder.root, "big.pmtiles")
        val writer = PMTilesWriter(file, PMTilesTileType.PNG, PMTilesCompression.NONE)
        // Distinct contents, so nothing folds into runs.
        val z = 8
        var count = 0
        for (x in 0 until 256) {
            for (y in 0 until 128) {
                writer.addTile(z, x, y, intToBytes(count++))
            }
        }
        val header = writer.finish(z, z, world)
        assertTrue("leaves were written", header.leafDirectoryLength > 0)
        assertTrue("the root fits the first 16 KiB", header.rootDirectoryOffset + header.rootDirectoryLength <= 16_384)
        PMTilesArchive.open(file.path).use { archive ->
            var expected = 0
            for (x in 0 until 256) {
                for (y in 0 until 128) {
                    assertArrayEquals("$z/$x/$y", intToBytes(expected++), archive.getTile(z, x, y))
                }
            }
            assertNull(archive.getTile(z, 0, 200))
        }
    }

    @Test
    fun abortLeavesNothingBehind() {
        val file = File(folder.root, "gone.pmtiles")
        val writer = PMTilesWriter(file, PMTilesTileType.PNG, PMTilesCompression.NONE)
        writer.addTile(0, 0, 0, byteArrayOf(1))
        writer.abort()
        assertEquals(0, folder.root.listFiles()!!.size)
    }

    @Test
    fun tilesCoveringAnAreaIncludeItsEdges() {
        val tokyo = PMTilesWriter.Bounds(west = 139.70, south = 35.65, east = 139.80, north = 35.70)
        val tiles = PMTilesExtract.tilesCovering(tokyo, 14, 14)
        // Tokyo Station's z14 tile is inside.
        assertTrue(Triple(14, 14552, 6451) in tiles)
        assertEquals(1, PMTilesExtract.tilesCovering(tokyo, 0, 0).size)
    }

    /**
     * An area of the fixture copied out tile for tile. Runs with
     * `-Dpmtiles.fixture=<dir>` like PMTilesArchiveTest.
     */
    @Test
    fun anExtractCopiesTheAreaExactly() {
        val dir = System.getProperty("pmtiles.fixture")?.let(::File)?.takeIf { it.isDirectory }
        assumeTrue("set -Dpmtiles.fixture to run", dir != null)
        val source = File(dir, "school.pmtiles").path
        val kanto = PMTilesWriter.Bounds(west = 138.5, south = 34.8, east = 140.9, north = 36.9)
        val output = File(folder.root, "kanto.pmtiles")
        val header =
            runBlocking { PMTilesExtract.extract(source, kanto, minZoom = 0, maxZoom = 8, output = output) }
        assertEquals(8, header.maxZoom)
        PMTilesArchive.open(source).use { original ->
            PMTilesArchive.open(output.path).use { copy ->
                assertEquals(original.metadata(), copy.metadata())
                var compared = 0
                for ((z, x, y) in PMTilesExtract.tilesCovering(kanto, 0, 8)) {
                    val expected = original.getTile(z, x, y)
                    assertArrayEquals("$z/$x/$y", expected, copy.getTile(z, x, y))
                    if (expected != null) compared++
                }
                assertTrue("compared $compared tiles", compared > 10)
                // Outside the area: not copied.
                assertNull(copy.getTile(8, 200, 120))
            }
        }
    }

    private fun intToBytes(value: Int) =
        byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())
}
