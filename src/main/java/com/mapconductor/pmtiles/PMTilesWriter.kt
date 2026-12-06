package com.mapconductor.pmtiles

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

/**
 * Writes a PMTiles v3 archive: tiles are added in any order, from any thread,
 * and [finish] lays out the header, directories, metadata and data.
 *
 * Tile bytes go to a scratch file as they arrive, so memory holds only the
 * directory entries, never the tiles. Identical tiles are stored once (the
 * ocean, an empty sea of imagery), and consecutive tile ids that share
 * content become one run-length entry.
 *
 * Tiles are stored exactly as given: pass them already compressed the way
 * [tileCompression] says.
 */
class PMTilesWriter(
    private val output: File,
    private val tileType: PMTilesTileType,
    private val tileCompression: PMTilesCompression,
) {
    private val scratch = File(output.parentFile, "${output.name}.tiles.tmp")
    private val data = RandomAccessFile(scratch, "rw").apply { setLength(0) }
    private val lock = Any()
    private val offsetsByHash = HashMap<String, Long>()
    private val entries = ArrayList<Entry>()
    private var dataLength = 0L
    private var closed = false

    private class Entry(
        val tileId: Long,
        val offset: Long,
        val length: Int,
    )

    /** Adds the tile at [z]/[x]/[y]. Adding a tile twice keeps both; do not. */
    fun addTile(
        z: Int,
        x: Int,
        y: Int,
        bytes: ByteArray,
    ) {
        val tileId = PMTilesArchive.zxyToTileId(z, x, y)
        val hash = digest(bytes)
        synchronized(lock) {
            check(!closed) { "the archive has been finished" }
            val offset =
                offsetsByHash.getOrPut(hash) {
                    val at = dataLength
                    data.seek(at)
                    data.write(bytes)
                    dataLength += bytes.size
                    at
                }
            entries += Entry(tileId, offset, bytes.size)
        }
    }

    /** How many tiles have been added. */
    val tileCount: Int get() = synchronized(lock) { entries.size }

    /**
     * Writes the archive to the output file and removes the scratch file.
     *
     * @param metadata the JSON metadata to carry, `{}` for none
     */
    fun finish(
        minZoom: Int,
        maxZoom: Int,
        bounds: Bounds,
        metadata: String = "{}",
    ): PMTilesHeader =
        synchronized(lock) {
            check(!closed) { "the archive has been finished" }
            closed = true
            try {
                write(minZoom, maxZoom, bounds, metadata)
            } finally {
                data.close()
                scratch.delete()
            }
        }

    /** Gives up: removes the scratch file and writes nothing. */
    fun abort() {
        synchronized(lock) {
            if (closed) return
            closed = true
            data.close()
            scratch.delete()
        }
    }

    /** Degrees: the area the archive says it covers. */
    data class Bounds(
        val west: Double,
        val south: Double,
        val east: Double,
        val north: Double,
    )

    private fun write(
        minZoom: Int,
        maxZoom: Int,
        bounds: Bounds,
        metadata: String,
    ): PMTilesHeader {
        entries.sortBy { it.tileId }
        val runs = runs(entries)
        val (root, leaves) = directories(runs)
        val metadataBytes = gzip(metadata.toByteArray(Charsets.UTF_8))

        val rootOffset = PMTilesHeader.LENGTH.toLong()
        val metadataOffset = rootOffset + root.size
        val leafOffset = metadataOffset + metadataBytes.size
        val dataOffset = leafOffset + leaves.size
        val distinct = offsetsByHash.size.toLong()
        val header =
            PMTilesHeader(
                rootDirectoryOffset = rootOffset,
                rootDirectoryLength = root.size.toLong(),
                metadataOffset = metadataOffset,
                metadataLength = metadataBytes.size.toLong(),
                leafDirectoryOffset = leafOffset,
                leafDirectoryLength = leaves.size.toLong(),
                tileDataOffset = dataOffset,
                tileDataLength = dataLength,
                addressedTilesCount = entries.size.toLong(),
                tileEntriesCount = runs.size.toLong(),
                tileContentsCount = distinct,
                // Tile data is in arrival order, not tile-id order.
                clustered = false,
                internalCompression = PMTilesCompression.GZIP,
                tileCompression = tileCompression,
                tileType = tileType,
                minZoom = minZoom,
                maxZoom = maxZoom,
                minLongitude = bounds.west,
                minLatitude = bounds.south,
                maxLongitude = bounds.east,
                maxLatitude = bounds.north,
                centerZoom = minZoom,
                centerLongitude = (bounds.west + bounds.east) / 2,
                centerLatitude = (bounds.south + bounds.north) / 2,
            )

        output.parentFile?.mkdirs()
        val partial = File(output.parentFile, "${output.name}.part")
        RandomAccessFile(partial, "rw").use { out ->
            out.setLength(0)
            out.write(header.toBytes())
            out.write(root)
            out.write(metadataBytes)
            out.write(leaves)
            val buffer = ByteArray(COPY_BUFFER)
            data.seek(0)
            var remaining = dataLength
            while (remaining > 0) {
                val read = data.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) throw IOException("scratch file ended early")
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
        // Only a complete archive takes the output's name.
        if (output.exists() && !output.delete()) throw IOException("could not replace $output")
        if (!partial.renameTo(output)) throw IOException("could not move the archive to $output")
        return header
    }

    companion object {
        private const val COPY_BUFFER = 64 * 1024

        /** The space the spec gives the header and the root directory together. */
        private const val ROOT_BUDGET = 16_384 - PMTilesHeader.LENGTH

        private fun digest(bytes: ByteArray): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }

        /** Folds consecutive ids that point at the same bytes into one entry. */
        private fun runs(sorted: List<Entry>): List<DirectoryEntry> {
            val result = ArrayList<DirectoryEntry>()
            for (entry in sorted) {
                val last = result.lastOrNull()
                if (last != null &&
                    last.offset == entry.offset &&
                    last.tileId + last.runLength == entry.tileId
                ) {
                    result[result.lastIndex] = last.copy(runLength = last.runLength + 1)
                } else {
                    result += DirectoryEntry(entry.tileId, entry.offset, entry.length, 1)
                }
            }
            return result
        }

        /**
         * The root directory, and the leaf directories when the entries do
         * not fit in the root: the root then points at leaves of a size that
         * makes it fit.
         */
        internal fun directories(entries: List<DirectoryEntry>): Pair<ByteArray, ByteArray> {
            val whole = gzip(serialize(entries))
            if (whole.size <= ROOT_BUDGET) return whole to ByteArray(0)
            var leafSize = 4096
            while (true) {
                val leaves = ByteArrayOutputStream()
                val pointers = ArrayList<DirectoryEntry>()
                for (start in entries.indices step leafSize) {
                    val chunk = entries.subList(start, minOf(entries.size, start + leafSize))
                    val bytes = gzip(serialize(chunk))
                    pointers += DirectoryEntry(chunk.first().tileId, leaves.size().toLong(), bytes.size, 0)
                    leaves.write(bytes)
                }
                val root = gzip(serialize(pointers))
                if (root.size <= ROOT_BUDGET) return root to leaves.toByteArray()
                leafSize *= 2
            }
        }

        /** The directory encoding of the spec: four columns of varints. */
        internal fun serialize(entries: List<DirectoryEntry>): ByteArray {
            val out = ByteArrayOutputStream()
            writeVarint(out, entries.size.toLong())
            var last = 0L
            for (entry in entries) {
                writeVarint(out, entry.tileId - last)
                last = entry.tileId
            }
            for (entry in entries) writeVarint(out, entry.runLength.toLong())
            for (entry in entries) writeVarint(out, entry.length.toLong())
            for ((i, entry) in entries.withIndex()) {
                val previous = if (i > 0) entries[i - 1] else null
                if (previous != null && entry.offset == previous.offset + previous.length) {
                    writeVarint(out, 0)
                } else {
                    writeVarint(out, entry.offset + 1)
                }
            }
            return out.toByteArray()
        }

        private fun writeVarint(
            out: ByteArrayOutputStream,
            value: Long,
        ) {
            var v = value
            while (v >= 0x80) {
                out.write(((v and 0x7f) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }

        private fun gzip(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(bytes) }
            return out.toByteArray()
        }
    }
}

/** One row of a directory as it is written. */
internal data class DirectoryEntry(
    val tileId: Long,
    val offset: Long,
    val length: Int,
    /** 0 for a pointer to a leaf directory. */
    val runLength: Int,
)

/** The header as the 127 bytes the spec lays out. */
internal fun PMTilesHeader.toBytes(): ByteArray {
    val buffer = ByteBuffer.allocate(PMTilesHeader.LENGTH).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put("PMTiles".toByteArray(Charsets.US_ASCII))
    buffer.put(3)
    listOf(
        rootDirectoryOffset,
        rootDirectoryLength,
        metadataOffset,
        metadataLength,
        leafDirectoryOffset,
        leafDirectoryLength,
        tileDataOffset,
        tileDataLength,
        addressedTilesCount,
        tileEntriesCount,
        tileContentsCount,
    ).forEach { buffer.putLong(it) }
    buffer.put(if (clustered) 1 else 0)
    buffer.put(internalCompression.code.toByte())
    buffer.put(tileCompression.code.toByte())
    buffer.put(tileType.code.toByte())
    buffer.put(minZoom.toByte())
    buffer.put(maxZoom.toByte())
    buffer.putInt(Math.round(minLongitude * 1e7).toInt())
    buffer.putInt(Math.round(minLatitude * 1e7).toInt())
    buffer.putInt(Math.round(maxLongitude * 1e7).toInt())
    buffer.putInt(Math.round(maxLatitude * 1e7).toInt())
    buffer.put(centerZoom.toByte())
    buffer.putInt(Math.round(centerLongitude * 1e7).toInt())
    buffer.putInt(Math.round(centerLatitude * 1e7).toInt())
    return buffer.array()
}
