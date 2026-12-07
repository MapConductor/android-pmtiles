package com.mapconductor.pmtiles

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the tiles in an archive are. */
enum class PMTilesTileType(
    internal val code: Int,
) {
    UNKNOWN(0),
    MVT(1),
    PNG(2),
    JPEG(3),
    WEBP(4),
    AVIF(5),
    ;

    /** Raster images, which a raster layer can show as they are. */
    val isRaster: Boolean get() = this == PNG || this == JPEG || this == WEBP || this == AVIF

    internal companion object {
        fun of(code: Int): PMTilesTileType = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/** How the directories, or the tiles, of an archive are compressed. */
enum class PMTilesCompression(
    internal val code: Int,
) {
    UNKNOWN(0),
    NONE(1),
    GZIP(2),
    BROTLI(3),
    ZSTD(4),
    ;

    internal companion object {
        fun of(code: Int): PMTilesCompression = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

/**
 * What an archive says about itself: zooms, bounds, tile type, compression.
 *
 * For a v3 archive this is the fixed 127-byte header at its start; offsets are
 * absolute positions in the archive. A v2 archive has no such header -- the
 * same facts come from its metadata JSON, and the v3-only offsets and counts
 * are 0. [specVersion] says which. The bounds and centre are in degrees; the
 * zooms are tile zooms.
 */
data class PMTilesHeader(
    val rootDirectoryOffset: Long,
    val rootDirectoryLength: Long,
    val metadataOffset: Long,
    val metadataLength: Long,
    val leafDirectoryOffset: Long,
    val leafDirectoryLength: Long,
    val tileDataOffset: Long,
    val tileDataLength: Long,
    val addressedTilesCount: Long,
    val tileEntriesCount: Long,
    val tileContentsCount: Long,
    val clustered: Boolean,
    val internalCompression: PMTilesCompression,
    val tileCompression: PMTilesCompression,
    val tileType: PMTilesTileType,
    val minZoom: Int,
    val maxZoom: Int,
    val minLongitude: Double,
    val minLatitude: Double,
    val maxLongitude: Double,
    val maxLatitude: Double,
    val centerZoom: Int,
    val centerLongitude: Double,
    val centerLatitude: Double,
    /** The PMTiles spec version of the archive: 2 or 3. */
    val specVersion: Int = 3,
) {
    companion object {
        /** Bytes the header takes. */
        const val LENGTH = 127

        /**
         * Reads a header from the first [LENGTH] bytes of an archive.
         *
         * @throws IOException if the bytes are not a PMTiles v3 header (v2 archives
         *   have none; [PMTilesArchive] reads them from their metadata)
         */
        @JvmStatic
        fun parse(bytes: ByteArray): PMTilesHeader {
            if (bytes.size < LENGTH) throw IOException("PMTiles header is ${bytes.size} bytes, expected $LENGTH")
            val magic = String(bytes, 0, 7, Charsets.US_ASCII)
            if (magic != "PMTiles") throw IOException("not a PMTiles archive")
            val version = bytes[7].toInt() and 0xff
            if (version != 3) throw IOException("PMTiles version $version is not supported; only versions 2 and 3 are")
            val buffer = ByteBuffer.wrap(bytes, 0, LENGTH).order(ByteOrder.LITTLE_ENDIAN)
            buffer.position(8)
            val longs = LongArray(11) { buffer.long }
            val clustered = buffer.get().toInt() == 1
            val internalCompression = PMTilesCompression.of(buffer.get().toInt() and 0xff)
            val tileCompression = PMTilesCompression.of(buffer.get().toInt() and 0xff)
            val tileType = PMTilesTileType.of(buffer.get().toInt() and 0xff)
            val minZoom = buffer.get().toInt() and 0xff
            val maxZoom = buffer.get().toInt() and 0xff
            val minLon = buffer.int / 1e7
            val minLat = buffer.int / 1e7
            val maxLon = buffer.int / 1e7
            val maxLat = buffer.int / 1e7
            val centerZoom = buffer.get().toInt() and 0xff
            val centerLon = buffer.int / 1e7
            val centerLat = buffer.int / 1e7
            return PMTilesHeader(
                rootDirectoryOffset = longs[0],
                rootDirectoryLength = longs[1],
                metadataOffset = longs[2],
                metadataLength = longs[3],
                leafDirectoryOffset = longs[4],
                leafDirectoryLength = longs[5],
                tileDataOffset = longs[6],
                tileDataLength = longs[7],
                addressedTilesCount = longs[8],
                tileEntriesCount = longs[9],
                tileContentsCount = longs[10],
                clustered = clustered,
                internalCompression = internalCompression,
                tileCompression = tileCompression,
                tileType = tileType,
                minZoom = minZoom,
                maxZoom = maxZoom,
                minLongitude = minLon,
                minLatitude = minLat,
                maxLongitude = maxLon,
                maxLatitude = maxLat,
                centerZoom = centerZoom,
                centerLongitude = centerLon,
                centerLatitude = centerLat,
            )
        }
    }
}
