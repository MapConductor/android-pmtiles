package com.mapconductor.pmtiles

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream

/**
 * Spec version 2 archives, written here byte by byte from the spec
 * (https://github.com/protomaps/PMTiles/blob/main/spec/v2/spec.md) and read
 * back through [PMTilesArchive].
 */
class PMTilesV2Test {
    @Test
    fun rootOnlyArchiveReadsTilesAndHeaderFromMetadata() {
        val tiles = mapOf(Triple(0, 0, 0) to "world", Triple(1, 1, 0) to "ne", Triple(2, 3, 1) to "deep")
        val file =
            v2Archive(
                metadata =
                    """{"name":"t","format":"pbf","compression":"gzip","minzoom":"0","maxzoom":"2",""" +
                        """"bounds":"-10.5,20,30,40.25","center":"1,2,1"}""",
                rootTiles = tiles.mapValues { gzip(it.value.toByteArray()) },
            )
        PMTilesArchive.open(file.path).use { archive ->
            val header = archive.header
            assertEquals(2, header.specVersion)
            assertEquals(PMTilesTileType.MVT, header.tileType)
            assertEquals(PMTilesCompression.GZIP, header.tileCompression)
            assertEquals(0, header.minZoom)
            assertEquals(2, header.maxZoom)
            assertEquals(-10.5, header.minLongitude, 0.0)
            assertEquals(40.25, header.maxLatitude, 0.0)
            assertEquals(1, header.centerZoom)
            for ((zxy, text) in tiles) {
                val (z, x, y) = zxy
                assertArrayEquals(text.toByteArray(), archive.getTile(z, x, y))
            }
            assertNull(archive.getTile(1, 0, 0))
            assertNull(archive.getTile(3, 0, 0)) // past maxzoom
            assertEquals('{', archive.metadata().first())
        }
    }

    @Test
    fun tilesBelowTheLeafZoomAreFoundThroughLeafDirectories() {
        // Root: z0 and z1 tiles, then leaves at z2. Each leaf holds the z2 tile
        // and its four z3 children.
        val root = linkedMapOf(Triple(0, 0, 0) to "z0".toByteArray(), Triple(1, 0, 1) to "z1".toByteArray())
        val leaves = LinkedHashMap<Triple<Int, Int, Int>, Map<Triple<Int, Int, Int>, ByteArray>>()
        for ((lx, ly) in listOf(0 to 0, 2 to 3)) {
            val leaf = LinkedHashMap<Triple<Int, Int, Int>, ByteArray>()
            leaf[Triple(2, lx, ly)] = "2/$lx/$ly".toByteArray()
            for (dx in 0..1) {
                for (dy in 0..1) {
                    leaf[Triple(3, lx * 2 + dx, ly * 2 + dy)] =
                        "3/${lx * 2 + dx}/${ly * 2 + dy}".toByteArray()
                }
            }
            leaves[Triple(2, lx, ly)] = leaf
        }
        val file =
            v2Archive(
                metadata = """{"format":"png","minzoom":0,"maxzoom":3,"bounds":[-180,-85,180,85]}""",
                rootTiles = root,
                leaves = leaves,
            )
        PMTilesArchive.open(file.path).use { archive ->
            assertEquals(PMTilesTileType.PNG, archive.header.tileType)
            assertEquals(PMTilesCompression.NONE, archive.header.tileCompression)
            assertEquals(-180.0, archive.header.minLongitude, 0.0)
            assertArrayEquals("z1".toByteArray(), archive.getTile(1, 0, 1))
            assertArrayEquals("2/2/3".toByteArray(), archive.getTile(2, 2, 3))
            assertArrayEquals("3/5/7".toByteArray(), archive.getTile(3, 5, 7))
            assertArrayEquals("3/0/1".toByteArray(), archive.getTile(3, 0, 1))
            assertNull(archive.getTile(3, 2, 2)) // its leaf (2/1/1) does not exist
            assertNull(archive.getTile(2, 0, 1))
            // The raw tile by Hilbert id goes through the same z/x/y lookup.
            assertArrayEquals("3/5/7".toByteArray(), archive.getRawTile(PMTilesArchive.zxyToTileId(3, 5, 7)))
        }
    }

    @Test
    fun version1IsRefused() {
        val bytes = ByteArray(16)
        bytes[0] = 'P'.code.toByte()
        bytes[1] = 'M'.code.toByte()
        bytes[2] = 1
        val file = File.createTempFile("pmtiles-v1", ".pmtiles").apply { deleteOnExit() }
        file.writeBytes(bytes)
        val error = assertThrows(IOException::class.java) { PMTilesArchive.open(file.path) }
        assertEquals("PMTiles version 1 is not supported; only versions 2 and 3 are", error.message)
    }

    @Test
    fun tileIdToZxyInvertsZxyToTileId() {
        for (z in 0..8) {
            val n = 1 shl z
            for (x in 0 until n step maxOf(1, n / 7)) {
                for (y in 0 until n step maxOf(1, n / 5)) {
                    assertEquals(Triple(z, x, y), PMTilesArchive.tileIdToZxy(PMTilesArchive.zxyToTileId(z, x, y)))
                }
            }
        }
        val deep = PMTilesArchive.zxyToTileId(26, (1 shl 26) - 1, 12345)
        assertEquals(Triple(26, (1 shl 26) - 1, 12345), PMTilesArchive.tileIdToZxy(deep))
    }

    @Test
    fun flatJsonReadsStringsNumbersAndBounds() {
        val json = FlatJson("""{"a":"x\"y","n":12,"s":"3","b":"1, 2,3,4","c":[5,6.5,7],"o":{"n":99}}""")
        assertEquals("x\\\"y", json.string("a"))
        assertEquals(12.0, json.number("n")!!, 0.0)
        assertEquals(3.0, json.number("s")!!, 0.0)
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0), json.numbers("b"))
        assertEquals(listOf(5.0, 6.5, 7.0), json.numbers("c"))
        assertNull(json.string("missing"))
    }

    // -- a v2 writer, straight from the spec ---------------------------------

    private fun v2Archive(
        metadata: String,
        rootTiles: Map<Triple<Int, Int, Int>, ByteArray>,
        leaves: Map<Triple<Int, Int, Int>, Map<Triple<Int, Int, Int>, ByteArray>> = emptyMap(),
    ): File {
        val headerSection = 512_000
        val body = ByteArrayOutputStream()

        fun place(bytes: ByteArray): Long {
            val offset = headerSection.toLong() + body.size()
            body.write(bytes)
            return offset
        }
        val rootEntries = ArrayList<ByteArray>()
        for ((zxy, data) in rootTiles.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }, { it.key.third }))) {
            rootEntries += entry(zxy, place(data), data.size, leaf = false)
        }
        for ((leafZxy, tiles) in leaves.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }, { it.key.third }))) {
            val leafEntries = ByteArrayOutputStream()
            for ((zxy, data) in tiles.entries
                .sortedWith(compareBy({ it.key.first }, { it.key.second }, { it.key.third }))) {
                leafEntries.write(entry(zxy, place(data), data.size, leaf = false))
            }
            val leafBytes = leafEntries.toByteArray()
            rootEntries += entry(leafZxy, place(leafBytes), leafBytes.size, leaf = true)
        }
        val meta = metadata.toByteArray()
        val head = ByteArrayOutputStream()
        head.write("PM".toByteArray())
        head.write(le(2, 2))
        head.write(le(meta.size.toLong(), 4))
        head.write(le(rootEntries.size.toLong(), 2))
        head.write(meta)
        rootEntries.forEach { head.write(it) }
        val section = head.toByteArray().copyOf(headerSection)
        val file = File.createTempFile("pmtiles-v2", ".pmtiles").apply { deleteOnExit() }
        file.writeBytes(section + body.toByteArray())
        return file
    }

    private fun entry(
        zxy: Triple<Int, Int, Int>,
        offset: Long,
        length: Int,
        leaf: Boolean,
    ): ByteArray =
        byteArrayOf((zxy.first or if (leaf) 0x80 else 0).toByte()) +
            le(zxy.second.toLong(), 3) + le(zxy.third.toLong(), 3) + le(offset, 6) + le(length.toLong(), 4)

    private fun le(
        value: Long,
        width: Int,
    ): ByteArray = ByteArray(width) { ((value ushr (8 * it)) and 0xff).toByte() }

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
}
