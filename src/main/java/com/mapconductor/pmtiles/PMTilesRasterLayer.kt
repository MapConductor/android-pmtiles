package com.mapconductor.pmtiles

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.mapconductor.compose.MapViewScope
import com.mapconductor.compose.raster.RasterLayer
import com.mapconductor.core.map.AttributionRule
import com.mapconductor.core.raster.RasterLayerSource
import com.mapconductor.core.raster.RasterLayerState
import com.mapconductor.core.raster.TileScheme
import com.mapconductor.core.tileserver.TileServerRegistry
import org.json.JSONObject
import java.util.UUID
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Shows a raster PMTiles archive (PNG, JPEG or WebP tiles) as a raster layer.
 *
 * Works on every map: the archive is read here and its tiles are handed to
 * the map through the local tile server, like any other raster layer. Only
 * the ranges a visible tile needs are read, so a remote archive can be any
 * size; the server has to support HTTP `Range`.
 *
 * ```kotlin
 * PMTilesRasterLayer(url = "https://example.com/terrain.pmtiles")
 * ```
 *
 * A vector archive (MVT tiles) has nothing to show here; give it to
 * `VectorTileLayer` as a `pmtiles://` source instead.
 *
 * @param url an `http(s)://` URL, a `file://` URL or a path on the device
 * @param headers sent with every request for the archive
 * @param tileSize the tiles' width in pixels; null reads it from a tile
 * @param attribution the credit to show; null uses the archive's own
 *   `attribution` metadata
 * @param onError told when the archive cannot be opened
 */
@Composable
fun MapViewScope.PMTilesRasterLayer(
    url: String,
    headers: Map<String, String> = emptyMap(),
    tileSize: Int? = null,
    opacity: Float = 1.0f,
    visible: Boolean = true,
    zIndex: Int = 0,
    attribution: String? = null,
    onError: ((Throwable) -> Unit)? = null,
) {
    val tileServer = remember { TileServerRegistry.get() }
    val currentOnError by rememberUpdatedState(onError)

    var opened by remember(url, headers) { mutableStateOf<Opened?>(null) }

    LaunchedEffect(url, headers, tileSize, attribution) {
        val result =
            withContext(Dispatchers.IO) {
                runCatching { Opened.open(url, headers, tileSize, attribution) }
            }
        result
            .onSuccess { opened = it }
            .onFailure { currentOnError?.invoke(it) }
    }

    val current = opened ?: return

    DisposableEffect(current) {
        tileServer.register(current.routeId, current.provider)
        onDispose {
            tileServer.unregister(current.routeId)
            current.archive.close()
        }
    }

    val state =
        remember(current) {
            RasterLayerState(
                id = "pmtiles-${current.routeId}",
                source =
                    RasterLayerSource.UrlTemplate(
                        template = tileServer.urlTemplate(current.routeId, current.tileSize),
                        tileSize = current.tileSize,
                        minZoom = current.archive.header.minZoom,
                        maxZoom = current.archive.header.maxZoom,
                        attributionRules = listOfNotNull(current.attribution?.let { AttributionRule(it) }),
                        scheme = TileScheme.XYZ,
                    ),
                opacity = opacity.coerceIn(0f, 1f),
                visible = visible,
                zIndex = zIndex,
            )
        }
    LaunchedEffect(state, opacity, visible, zIndex) {
        state.opacity = opacity.coerceIn(0f, 1f)
        state.visible = visible
        state.zIndex = zIndex
    }

    RasterLayer(state = state)
}

/** An archive opened for a raster layer, with what the layer needs to know about it. */
private class Opened(
    val archive: PMTilesArchive,
    val provider: PMTilesTileProvider,
    val tileSize: Int,
    val attribution: String?,
) {
    val routeId = "pmtiles-${UUID.randomUUID()}"

    companion object {
        fun open(
            url: String,
            headers: Map<String, String>,
            tileSize: Int?,
            attribution: String?,
        ): Opened {
            val archive = PMTilesArchive.open(url, headers)
            try {
                val provider = PMTilesTileProvider(archive)
                val credit =
                    attribution ?: runCatching {
                        JSONObject(archive.metadata()).optString("attribution").takeIf { it.isNotBlank() }
                    }.getOrNull()
                return Opened(
                    archive = archive,
                    provider = provider,
                    tileSize = tileSize ?: measureTileSize(archive) ?: DEFAULT_TILE_SIZE,
                    attribution = credit,
                )
            } catch (e: Throwable) {
                archive.close()
                throw e
            }
        }

        /** The width of the tile at the archive's centre, or of the world tile. */
        private fun measureTileSize(archive: PMTilesArchive): Int? {
            val header = archive.header
            val z = header.minZoom
            val n = 1 shl z
            val x = (((header.centerLongitude + 180.0) / 360.0) * n).toInt().coerceIn(0, n - 1)
            val latRad = Math.toRadians(header.centerLatitude.coerceIn(-85.0511, 85.0511))
            val y =
                (((1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0) * n)
                    .toInt()
                    .coerceIn(0, n - 1)
            val bytes = runCatching { archive.getTile(z, x, y) }.getOrNull() ?: return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            return options.outWidth.takeIf { it > 0 }
        }

        private const val DEFAULT_TILE_SIZE = 256
    }
}
