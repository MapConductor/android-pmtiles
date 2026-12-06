package com.mapconductor.pmtiles

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Copies an area of an archive into a new archive on the device, for use
 * without the network.
 *
 * Only the tiles that cover the area at the chosen zooms are read, so a
 * city can be taken out of a planet-sized archive on a server. The copy is
 * an ordinary PMTiles archive: show it with [PMTilesRasterLayer], or name it
 * in a style as `pmtiles://<path>`.
 *
 * ```kotlin
 * PMTilesExtract.extract(
 *     source = "https://example.com/imagery.pmtiles",
 *     area = PMTilesWriter.Bounds(west = -118.32, south = 36.56, east = -118.26, north = 36.59),
 *     minZoom = 8,
 *     maxZoom = 15,
 *     output = File(context.filesDir, "whitney.pmtiles"),
 * )
 * ```
 */
object PMTilesExtract {
    /** How far an extract has got. */
    data class Progress(
        val done: Int,
        val total: Int,
    )

    /** The most tiles one extract will copy. */
    const val MAX_TILES = 100_000

    /**
     * Copies the tiles of [source] that cover [area] at [minZoom]..[maxZoom]
     * into [output], replacing it. The zooms are narrowed to the ones the
     * archive has. Tiles stay compressed as they were; the metadata is
     * carried over. Nothing is left at [output] if this fails or is
     * cancelled.
     *
     * @return the header of the archive written
     * @throws java.io.IOException when a tile cannot be read; tiles the
     *   archive does not have are simply left out
     * @throws IllegalArgumentException when the area needs more than
     *   [MAX_TILES] tiles
     */
    suspend fun extract(
        source: String,
        area: PMTilesWriter.Bounds,
        minZoom: Int,
        maxZoom: Int,
        output: File,
        headers: Map<String, String> = emptyMap(),
        parallelism: Int = 8,
        onProgress: (Progress) -> Unit = {},
    ): PMTilesHeader =
        withContext(Dispatchers.IO) {
            PMTilesArchive.open(source, headers).use { archive ->
                extract(archive, area, minZoom, maxZoom, output, parallelism, onProgress)
            }
        }

    /** [extract] from an archive already open. */
    suspend fun extract(
        archive: PMTilesArchive,
        area: PMTilesWriter.Bounds,
        minZoom: Int,
        maxZoom: Int,
        output: File,
        parallelism: Int = 8,
        onProgress: (Progress) -> Unit = {},
    ): PMTilesHeader =
        withContext(Dispatchers.IO) {
            val header = archive.header
            val from = maxOf(minZoom, header.minZoom)
            val to = minOf(maxZoom, header.maxZoom)
            require(from <= to) {
                "zooms $minZoom..$maxZoom miss the archive's ${header.minZoom}..${header.maxZoom}"
            }
            // The archive cannot have tiles outside its own bounds.
            val clipped =
                PMTilesWriter.Bounds(
                    west = maxOf(area.west, header.minLongitude),
                    south = maxOf(area.south, header.minLatitude),
                    east = minOf(area.east, header.maxLongitude),
                    north = minOf(area.north, header.maxLatitude),
                )
            require(clipped.west < clipped.east && clipped.south < clipped.north) {
                "the area is outside the archive"
            }
            val tiles = tilesCovering(clipped, from, to)
            require(tiles.size <= MAX_TILES) {
                "${tiles.size} tiles; shrink the area or the zoom range (at most $MAX_TILES)"
            }

            val writer = PMTilesWriter(output, header.tileType, header.tileCompression)
            try {
                val done = AtomicInteger()
                onProgress(Progress(0, tiles.size))
                val gate = Semaphore(parallelism.coerceAtLeast(1))
                coroutineScope {
                    tiles
                        .map { (z, x, y) ->
                            async {
                                gate.withPermit {
                                    ensureActive()
                                    archive
                                        .getRawTile(PMTilesArchive.zxyToTileId(z, x, y))
                                        ?.let { writer.addTile(z, x, y, it) }
                                    onProgress(Progress(done.incrementAndGet(), tiles.size))
                                }
                            }
                        }.awaitAll()
                }
                val metadata = runCatching { archive.metadata() }.getOrDefault("{}")
                writer.finish(from, to, clipped, metadata)
            } catch (error: Throwable) {
                writer.abort()
                throw error
            }
        }

    /** Every z/x/y at [minZoom]..[maxZoom] that touches [area]. */
    internal fun tilesCovering(
        area: PMTilesWriter.Bounds,
        minZoom: Int,
        maxZoom: Int,
    ): List<Triple<Int, Int, Int>> {
        val result = ArrayList<Triple<Int, Int, Int>>()
        for (z in minZoom..maxZoom) {
            val n = 1 shl z
            val x0 = tileX(area.west, z).coerceIn(0, n - 1)
            val x1 = tileX(area.east, z).coerceIn(0, n - 1)
            val y0 = tileY(area.north, z).coerceIn(0, n - 1)
            val y1 = tileY(area.south, z).coerceIn(0, n - 1)
            for (x in x0..x1) {
                for (y in y0..y1) result += Triple(z, x, y)
                if (result.size > MAX_TILES) return result
            }
        }
        return result
    }

    private fun tileX(
        longitude: Double,
        z: Int,
    ): Int = floor((longitude + 180.0) / 360.0 * (1 shl z)).toInt()

    private fun tileY(
        latitude: Double,
        z: Int,
    ): Int {
        val lat = Math.toRadians(latitude.coerceIn(-85.0511, 85.0511))
        return floor((1.0 - ln(tan(lat) + 1.0 / kotlin.math.cos(lat)) / PI) / 2.0 * (1 shl z)).toInt()
    }
}
