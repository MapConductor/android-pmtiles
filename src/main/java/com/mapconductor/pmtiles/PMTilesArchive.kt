package com.mapconductor.pmtiles

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * A PMTiles archive, spec version 3 or 2, read a range at a time.
 *
 * [open] reads the header and the root directory; after that a tile costs
 * one read, or two the first time its leaf directory is needed. Directories
 * are kept, so a session of panning settles into one read per tile.
 *
 * Version 2 (deprecated, see [PMTilesV2]) is read the same way: its root
 * directory sits in the first 512,000 bytes, and its zooms, bounds, tile type
 * and compression come from the metadata JSON into the same [header].
 *
 * Tiles come back decompressed: a vector tile is plain MVT, an image is the
 * image. Safe to use from several threads.
 */
class PMTilesArchive private constructor(
    private val source: PMTilesByteSource,
) : Closeable {
    @Volatile
    private var state: State = load()

    /** The archive's header, as read when it was opened. */
    val header: PMTilesHeader get() = state.header

    private class State(
        val header: PMTilesHeader,
        /** A v3 root directory, or null for v2. */
        val root: Directory?,
        /** A v2 root directory and metadata, or null for v3. */
        val v2Root: V2Directory? = null,
        val v2Metadata: String? = null,
    )

    /** Leaf directories by offset: [Directory] for v3, [V2Directory] for v2. */
    private val leaves =
        object : LinkedHashMap<Long, Any>(LEAF_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Any>?): Boolean =
                size > LEAF_CACHE_ENTRIES
        }

    private fun load(): State {
        // The spec keeps the header and the root directory in the first
        // 16 KiB, so one read brings both.
        val start = source.read(0, INITIAL_READ_BYTES)
        if (PMTilesV2.recognises(start)) return loadV2(start)
        val header = PMTilesHeader.parse(start)
        if (header.internalCompression != PMTilesCompression.NONE &&
            header.internalCompression != PMTilesCompression.GZIP
        ) {
            throw IOException("PMTiles directories compressed with ${header.internalCompression} are not supported")
        }
        val rootEnd = header.rootDirectoryOffset + header.rootDirectoryLength
        val rootBytes =
            if (rootEnd <= start.size) {
                start.copyOfRange(header.rootDirectoryOffset.toInt(), rootEnd.toInt())
            } else {
                source.read(header.rootDirectoryOffset, header.rootDirectoryLength.toInt())
            }
        return State(header, Directory.parse(decompress(rootBytes, header.internalCompression)))
    }

    /** v2: the root directory follows the metadata, both near the start. */
    private fun loadV2(start: ByteArray): State {
        if (PMTilesV2.version(start) == 1) {
            throw IOException("PMTiles version 1 is not supported; only versions 2 and 3 are")
        }
        val needed = PMTilesV2.prefixLength(start)
        val prefix = if (needed <= start.size) start else source.read(0, needed)
        val opened = PMTilesV2.open(prefix)
        return State(opened.header, root = null, v2Root = opened.root, v2Metadata = opened.metadata)
    }

    /** The JSON metadata the archive carries: layers, attribution, and so on. */
    fun metadata(): String =
        retryingOnChange {
            state.v2Metadata?.let { return@retryingOnChange it.ifEmpty { "{}" } }
            val header = state.header
            if (header.metadataLength == 0L) return@retryingOnChange "{}"
            val bytes = source.read(header.metadataOffset, header.metadataLength.toInt())
            String(decompress(bytes, header.internalCompression), Charsets.UTF_8)
        }

    /**
     * The tile at [z]/[x]/[y] (XYZ, y down), decompressed; null when the
     * archive has no tile there.
     *
     * @throws IOException when it cannot be read now -- the network, not the
     *   archive. Callers retry that; null is final.
     */
    fun getTile(
        z: Int,
        x: Int,
        y: Int,
    ): ByteArray? {
        if (z < 0 || z > MAX_ZOOM) return null
        val n = 1 shl z
        if (x < 0 || y < 0 || x >= n || y >= n) return null
        val current = state.header
        if (z < current.minZoom || z > current.maxZoom) return null
        val raw = getRawTile(z, x, y) ?: return null
        return decompress(raw, state.header.tileCompression)
    }

    /** The tile at [z]/[x]/[y] as stored, still compressed; null when there is none. */
    fun getRawTile(
        z: Int,
        x: Int,
        y: Int,
    ): ByteArray? =
        if (state.v2Root != null) {
            getRawTileV2(z, x, y)
        } else {
            getRawTile(zxyToTileId(z, x, y))
        }

    /** The tile with Hilbert id [tileId] as stored, still compressed. */
    fun getRawTile(tileId: Long): ByteArray? {
        if (state.v2Root != null) {
            val (z, x, y) = tileIdToZxy(tileId)
            return getRawTileV2(z, x, y)
        }
        return retryingOnChange {
            val current = state
            val header = current.header
            var directory = current.root ?: return@retryingOnChange getRawTile(tileId)
            repeat(MAX_DIRECTORY_DEPTH) {
                val entry = directory.find(tileId) ?: return@retryingOnChange null
                if (entry.runLength > 0) {
                    return@retryingOnChange source.read(header.tileDataOffset + entry.offset, entry.length)
                }
                directory = leaf(header, header.leafDirectoryOffset + entry.offset, entry.length)
            }
            throw IOException("PMTiles directories nest deeper than $MAX_DIRECTORY_DEPTH levels")
        }
    }

    private fun getRawTileV2(
        z: Int,
        x: Int,
        y: Int,
    ): ByteArray? =
        retryingOnChange {
            var directory = state.v2Root ?: return@retryingOnChange getRawTile(z, x, y)
            repeat(MAX_DIRECTORY_DEPTH) {
                val found = directory.find(z, x, y) ?: return@retryingOnChange null
                if (!found.isLeaf) return@retryingOnChange source.read(found.offset, found.length)
                directory = leafV2(found.offset, found.length)
            }
            throw IOException("PMTiles directories nest deeper than $MAX_DIRECTORY_DEPTH levels")
        }

    private fun leafV2(
        offset: Long,
        length: Int,
    ): V2Directory {
        synchronized(leaves) { leaves[offset] as? V2Directory }?.let { return it }
        val parsed = V2Directory.parse(source.read(offset, length))
        synchronized(leaves) { leaves[offset] = parsed }
        return parsed
    }

    private fun leaf(
        header: PMTilesHeader,
        offset: Long,
        length: Int,
    ): Directory {
        synchronized(leaves) { leaves[offset] as? Directory }?.let { return it }
        // Read outside the lock: two threads may fetch the same leaf once
        // each, which is cheaper than every tile waiting behind one fetch.
        val parsed = Directory.parse(decompress(source.read(offset, length), header.internalCompression))
        synchronized(leaves) { leaves[offset] = parsed }
        return parsed
    }

    /**
     * Runs [block]; if the archive on the server was replaced meanwhile, reads
     * the new one's header and directories and runs it once more.
     */
    private inline fun <T> retryingOnChange(block: () -> T): T =
        try {
            block()
        } catch (changed: PMTilesChangedException) {
            (source as? HttpRangeSource)?.forgetVersion()
            synchronized(leaves) { leaves.clear() }
            state = load()
            block()
        }

    override fun close() {
        source.close()
    }

    companion object {
        /** The deepest zoom a Hilbert tile id can address in 64 bits. */
        const val MAX_ZOOM = 26

        private const val INITIAL_READ_BYTES = 16_384
        private const val MAX_DIRECTORY_DEPTH = 4
        private const val LEAF_CACHE_ENTRIES = 64

        /**
         * Opens the archive at [location] -- an `http(s)://` URL, a `file://`
         * URL or a path -- and reads its header and root directory. Does I/O:
         * call it off the main thread.
         */
        @JvmStatic
        @JvmOverloads
        fun open(
            location: String,
            headers: Map<String, String> = emptyMap(),
        ): PMTilesArchive = open(PMTilesByteSource.of(location, headers))

        /** Opens an archive read through [source]. Does I/O. */
        @JvmStatic
        fun open(source: PMTilesByteSource): PMTilesArchive = PMTilesArchive(source)

        /**
         * The Hilbert tile id of [z]/[x]/[y]: tiles of lower zooms first,
         * then along a Hilbert curve within the zoom.
         */
        @JvmStatic
        fun zxyToTileId(
            z: Int,
            x: Int,
            y: Int,
        ): Long {
            require(z in 0..MAX_ZOOM) { "zoom $z is outside 0..$MAX_ZOOM" }
            val n = 1L shl z
            require(x in 0 until n && y in 0 until n) { "tile $z/$x/$y is outside the zoom" }
            // Tiles in all lower zooms: (4^z - 1) / 3.
            val acc = ((1L shl (2 * z)) - 1) / 3
            var tx = x.toLong()
            var ty = y.toLong()
            var d = 0L
            var s = n / 2
            while (s > 0) {
                val rx = if (tx and s > 0) 1L else 0L
                val ry = if (ty and s > 0) 1L else 0L
                d += s * s * ((3 * rx) xor ry)
                if (ry == 0L) {
                    if (rx == 1L) {
                        tx = s - 1 - tx
                        ty = s - 1 - ty
                    }
                    val t = tx
                    tx = ty
                    ty = t
                }
                s /= 2
            }
            return acc + d
        }

        /** The [z]/[x]/[y] of Hilbert id [tileId]: the inverse of [zxyToTileId]. */
        @JvmStatic
        fun tileIdToZxy(tileId: Long): Triple<Int, Int, Int> {
            require(tileId >= 0) { "tile id $tileId is negative" }
            var acc = 0L
            for (z in 0..MAX_ZOOM) {
                val count = 1L shl (2 * z)
                if (tileId < acc + count) {
                    var d = tileId - acc
                    var tx = 0L
                    var ty = 0L
                    var s = 1L
                    val n = 1L shl z
                    while (s < n) {
                        val rx = 1L and (d / 2)
                        val ry = 1L and (d xor rx)
                        if (ry == 0L) {
                            if (rx == 1L) {
                                tx = s - 1 - tx
                                ty = s - 1 - ty
                            }
                            val t = tx
                            tx = ty
                            ty = t
                        }
                        tx += s * rx
                        ty += s * ry
                        d /= 4
                        s *= 2
                    }
                    return Triple(z, tx.toInt(), ty.toInt())
                }
                acc += count
            }
            throw IllegalArgumentException("tile id $tileId is beyond zoom $MAX_ZOOM")
        }

        internal fun decompress(
            bytes: ByteArray,
            compression: PMTilesCompression,
        ): ByteArray =
            when (compression) {
                PMTilesCompression.NONE, PMTilesCompression.UNKNOWN -> bytes
                PMTilesCompression.GZIP ->
                    // Some archives mark gzip yet store a tile as is.
                    if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                        GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                    } else {
                        bytes
                    }
                else -> throw IOException("PMTiles compression $compression is not supported")
            }
    }
}

/** One directory: entries sorted by tile id. */
internal class Directory(
    private val tileIds: LongArray,
    private val runLengths: IntArray,
    private val lengths: IntArray,
    private val offsets: LongArray,
) {
    class Entry(
        val tileId: Long,
        val offset: Long,
        val length: Int,
        /** 0 for a leaf directory, otherwise how many consecutive ids share the tile. */
        val runLength: Int,
    )

    val size: Int get() = tileIds.size

    fun find(tileId: Long): Entry? {
        var low = 0
        var high = tileIds.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val cmp = tileId.compareTo(tileIds[mid])
            when {
                cmp > 0 -> low = mid + 1
                cmp < 0 -> high = mid - 1
                else -> return entry(mid)
            }
        }
        // `high` is now the last entry before the id: a leaf that may hold
        // it, or a run that may cover it.
        if (high >= 0) {
            if (runLengths[high] == 0) return entry(high)
            if (tileId - tileIds[high] < runLengths[high]) return entry(high)
        }
        return null
    }

    private fun entry(i: Int) = Entry(tileIds[i], offsets[i], lengths[i], runLengths[i])

    companion object {
        fun parse(bytes: ByteArray): Directory {
            val reader = VarintReader(bytes)
            val count = reader.next().toInt()
            val tileIds = LongArray(count)
            var last = 0L
            for (i in 0 until count) {
                last += reader.next()
                tileIds[i] = last
            }
            val runLengths = IntArray(count) { reader.next().toInt() }
            val lengths = IntArray(count) { reader.next().toInt() }
            val offsets = LongArray(count)
            for (i in 0 until count) {
                val value = reader.next()
                offsets[i] =
                    if (value == 0L && i > 0) {
                        offsets[i - 1] + lengths[i - 1]
                    } else {
                        value - 1
                    }
            }
            return Directory(tileIds, runLengths, lengths, offsets)
        }
    }
}

private class VarintReader(
    private val bytes: ByteArray,
) {
    private var position = 0

    fun next(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            if (position >= bytes.size) throw IOException("PMTiles directory ends inside a varint")
            val b = bytes[position++].toInt() and 0xff
            result = result or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
            if (shift > 63) throw IOException("PMTiles directory has a varint longer than 64 bits")
        }
    }
}
