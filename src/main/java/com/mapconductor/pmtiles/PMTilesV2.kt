package com.mapconductor.pmtiles

import java.io.IOException

/**
 * PMTiles spec version 2 (https://github.com/protomaps/PMTiles/blob/main/spec/v2/spec.md).
 *
 * Deprecated by version 3 but still found in the wild. Read only: nothing
 * here writes it. The differences from v3 that matter to a reader:
 *
 *  - The header is `"PM"`, a 2-byte version, a 4-byte metadata length and a
 *    2-byte root entry count, then the metadata JSON, then the root
 *    directory -- all in the first 512,000 bytes. Integers are little-endian.
 *  - There is no binary header of zooms, bounds, tile type or compression:
 *    they live in the metadata JSON, which v2 requires to carry `bounds`,
 *    `minzoom` and `maxzoom`. Type and compression come from the MBTiles-style
 *    `format` and `compression` keys when present.
 *  - A directory is a run of 17-byte entries (z 1, x 3, y 3, offset 6,
 *    length 4), sorted by z, x, y. The top bit of z marks a leaf directory
 *    rather than a tile. Leaf entries come after tile entries and share one
 *    z. Offsets are absolute positions in the archive.
 *  - Nothing is compressed but the tiles.
 */
internal object PMTilesV2 {
    /** The fixed header section; the root directory is inside it. */
    const val HEADER_SECTION_BYTES = 512_000

    private const val PREFIX_BYTES = 10
    private const val ENTRY_BYTES = 17

    /** True when [bytes] start like a v1 or v2 archive (and not like v3). */
    fun recognises(bytes: ByteArray): Boolean =
        bytes.size >= PREFIX_BYTES &&
            bytes[0] == 'P'.code.toByte() &&
            bytes[1] == 'M'.code.toByte() &&
            version(bytes) in 1..2

    fun version(bytes: ByteArray): Int = u16(bytes, 2)

    /** How many bytes from the start hold the metadata and the root directory. */
    fun prefixLength(bytes: ByteArray): Int {
        val metadataLength = u32(bytes, 4)
        val rootEntries = u16(bytes, 8)
        val end = PREFIX_BYTES + metadataLength + rootEntries.toLong() * ENTRY_BYTES
        if (end >
            HEADER_SECTION_BYTES
        ) {
            throw IOException("PMTiles v2 header section overruns $HEADER_SECTION_BYTES bytes")
        }
        return end.toInt()
    }

    class Opened(
        val header: PMTilesHeader,
        val metadata: String,
        val root: V2Directory,
    )

    /** Reads [bytes], which hold at least [prefixLength] bytes from the start. */
    fun open(bytes: ByteArray): Opened {
        val version = version(bytes)
        if (version != 2) throw IOException("PMTiles version $version is not supported; only versions 2 and 3 are")
        val metadataLength = u32(bytes, 4).toInt()
        val rootEntries = u16(bytes, 8)
        val end = prefixLength(bytes)
        if (bytes.size < end) throw IOException("PMTiles v2 header section is cut short")
        val metadata = String(bytes, PREFIX_BYTES, metadataLength, Charsets.UTF_8)
        val root = V2Directory.parse(bytes, PREFIX_BYTES + metadataLength, rootEntries)
        return Opened(header(metadata, root, metadataLength, rootEntries), metadata, root)
    }

    private fun header(
        metadata: String,
        root: V2Directory,
        metadataLength: Int,
        rootEntries: Int,
    ): PMTilesHeader {
        val json = FlatJson(metadata)
        val format = json.string("format")?.lowercase()
        val tileType =
            when (format) {
                "pbf", "mvt" -> PMTilesTileType.MVT
                "png" -> PMTilesTileType.PNG
                "jpg", "jpeg" -> PMTilesTileType.JPEG
                "webp" -> PMTilesTileType.WEBP
                "avif" -> PMTilesTileType.AVIF
                else -> PMTilesTileType.UNKNOWN
            }
        // MBTiles practice: vector tiles are gzipped unless said otherwise.
        // Decompression looks for the gzip magic first, so a wrong guess
        // costs nothing.
        val tileCompression =
            when (json.string("compression")?.lowercase()) {
                "gzip" -> PMTilesCompression.GZIP
                "none" -> PMTilesCompression.NONE
                "br", "brotli" -> PMTilesCompression.BROTLI
                "zstd" -> PMTilesCompression.ZSTD
                else ->
                    if (tileType == PMTilesTileType.MVT ||
                        tileType == PMTilesTileType.UNKNOWN
                    ) {
                        PMTilesCompression.GZIP
                    } else {
                        PMTilesCompression.NONE
                    }
            }
        val bounds = json.numbers("bounds")
        val center = json.numbers("center")
        val minZoom = json.number("minzoom")?.toInt() ?: root.lowestZoom() ?: 0
        val maxZoom = json.number("maxzoom")?.toInt() ?: PMTilesArchive.MAX_ZOOM
        val west = bounds?.getOrNull(0) ?: -180.0
        val south = bounds?.getOrNull(1) ?: -85.05112878
        val east = bounds?.getOrNull(2) ?: 180.0
        val north = bounds?.getOrNull(3) ?: 85.05112878
        return PMTilesHeader(
            rootDirectoryOffset = (PREFIX_BYTES + metadataLength).toLong(),
            rootDirectoryLength = rootEntries.toLong() * ENTRY_BYTES,
            metadataOffset = PREFIX_BYTES.toLong(),
            metadataLength = metadataLength.toLong(),
            leafDirectoryOffset = 0,
            leafDirectoryLength = 0,
            tileDataOffset = 0,
            tileDataLength = 0,
            addressedTilesCount = 0,
            tileEntriesCount = 0,
            tileContentsCount = 0,
            clustered = false,
            internalCompression = PMTilesCompression.NONE,
            tileCompression = tileCompression,
            tileType = tileType,
            minZoom = minZoom,
            maxZoom = maxZoom,
            minLongitude = west,
            minLatitude = south,
            maxLongitude = east,
            maxLatitude = north,
            centerZoom = center?.getOrNull(2)?.toInt() ?: minZoom,
            centerLongitude = center?.getOrNull(0) ?: (west + east) / 2,
            centerLatitude = center?.getOrNull(1) ?: (south + north) / 2,
            specVersion = 2,
        )
    }

    internal fun u16(
        bytes: ByteArray,
        at: Int,
    ): Int = (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    internal fun u32(
        bytes: ByteArray,
        at: Int,
    ): Long = uLE(bytes, at, 4)

    /** An unsigned little-endian integer of [width] bytes. */
    internal fun uLE(
        bytes: ByteArray,
        at: Int,
        width: Int,
    ): Long {
        var value = 0L
        for (i in width - 1 downTo 0) value = (value shl 8) or (bytes[at + i].toLong() and 0xff)
        return value
    }
}

/**
 * One v2 directory: tile entries sorted by z, x, y, then leaf entries, which
 * all name the same zoom.
 */
internal class V2Directory private constructor(
    private val z: IntArray,
    private val x: IntArray,
    private val y: IntArray,
    private val offsets: LongArray,
    private val lengths: IntArray,
    /** Index of the first leaf entry; [size] when there are none. */
    private val firstLeaf: Int,
) {
    class Found(
        val offset: Long,
        val length: Int,
        val isLeaf: Boolean,
    )

    val size: Int get() = z.size

    fun lowestZoom(): Int? = if (firstLeaf > 0) z[0] else null

    /**
     * The tile at [tz]/[tx]/[ty] if this directory has it; otherwise the leaf
     * directory that would, if any.
     */
    fun find(
        tz: Int,
        tx: Int,
        ty: Int,
    ): Found? {
        search(0, firstLeaf, tz, tx, ty)?.let { return Found(offsets[it], lengths[it], isLeaf = false) }
        if (firstLeaf == size) return null
        val leafZoom = z[firstLeaf]
        if (tz < leafZoom) return null
        val shift = tz - leafZoom
        val i = search(firstLeaf, size, leafZoom, tx ushr shift, ty ushr shift) ?: return null
        return Found(offsets[i], lengths[i], isLeaf = true)
    }

    private fun search(
        from: Int,
        until: Int,
        tz: Int,
        tx: Int,
        ty: Int,
    ): Int? {
        var low = from
        var high = until - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val cmp =
                when {
                    z[mid] != tz -> z[mid].compareTo(tz)
                    x[mid] != tx -> x[mid].compareTo(tx)
                    else -> y[mid].compareTo(ty)
                }
            when {
                cmp < 0 -> low = mid + 1
                cmp > 0 -> high = mid - 1
                else -> return mid
            }
        }
        return null
    }

    companion object {
        private const val ENTRY_BYTES = 17

        fun parse(bytes: ByteArray): V2Directory {
            if (bytes.size % ENTRY_BYTES !=
                0
            ) {
                throw IOException("PMTiles v2 directory is ${bytes.size} bytes, not a multiple of 17")
            }
            return parse(bytes, 0, bytes.size / ENTRY_BYTES)
        }

        fun parse(
            bytes: ByteArray,
            start: Int,
            count: Int,
        ): V2Directory {
            val z = IntArray(count)
            val x = IntArray(count)
            val y = IntArray(count)
            val offsets = LongArray(count)
            val lengths = IntArray(count)
            var firstLeaf = count
            for (i in 0 until count) {
                val at = start + i * ENTRY_BYTES
                val rawZ = bytes[at].toInt() and 0xff
                val leaf = rawZ and 0x80 != 0
                if (leaf && firstLeaf == count) firstLeaf = i
                if (!leaf &&
                    firstLeaf != count
                ) {
                    throw IOException("PMTiles v2 directory has a tile entry after a leaf entry")
                }
                z[i] = rawZ and 0x7f
                x[i] = PMTilesV2.uLE(bytes, at + 1, 3).toInt()
                y[i] = PMTilesV2.uLE(bytes, at + 4, 3).toInt()
                offsets[i] = PMTilesV2.uLE(bytes, at + 7, 6)
                lengths[i] = PMTilesV2.uLE(bytes, at + 13, 4).toInt()
            }
            return V2Directory(z, x, y, offsets, lengths, firstLeaf)
        }
    }
}

/**
 * Reads the top-level keys of a JSON object that v2 metadata uses: strings,
 * numbers, and number lists written either as a JSON array or as an
 * MBTiles-style comma-separated string.
 *
 * Not a JSON parser: nested objects are skipped over as text, which is
 * enough for the handful of flat keys asked for. Kept here so the module has
 * no JSON dependency, and so JVM unit tests (where `org.json` is a stub) run.
 */
internal class FlatJson(
    private val text: String,
) {
    fun string(key: String): String? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(text) ?: return null
        return m.groupValues[1]
    }

    fun number(key: String): Double? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"?\\s*(-?[0-9.eE+-]+)").find(text) ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }

    fun numbers(key: String): List<Double>? {
        val m =
            Regex("\"${Regex.escape(key)}\"\\s*:\\s*(?:\\[([^\\]]*)]|\"([^\"]*)\")").find(text) ?: return null
        val list = (m.groupValues[1].ifEmpty { m.groupValues[2] }).split(',').mapNotNull { it.trim().toDoubleOrNull() }
        return list.ifEmpty { null }
    }
}
