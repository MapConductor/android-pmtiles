package com.mapconductor.pmtiles

import com.mapconductor.core.tileserver.TileProviderInterface
import com.mapconductor.core.tileserver.TileRequest

/**
 * Serves the image tiles of a raster archive through the local tile server.
 *
 * The tile goes out as it is stored -- PNG, JPEG or WebP -- so nothing is
 * decoded or drawn here. Where the archive has no tile the server answers
 * with a transparent one; a read that failed is thrown, which the server
 * answers with 503 so the map asks again.
 */
class PMTilesTileProvider(
    private val archive: PMTilesArchive,
) : TileProviderInterface {
    init {
        require(archive.header.tileType.isRaster) {
            "a ${archive.header.tileType} archive has no images to show; draw it with VectorTileLayer"
        }
    }

    override fun renderTile(request: TileRequest): ByteArray? = archive.getTile(request.z, request.x, request.y)
}
