# MapConductor PMTiles

`android-pmtiles` reads [PMTiles](https://github.com/protomaps/PMTiles) archives for MapConductor
map views. An archive is read a range at a time -- over HTTP `Range` requests or from a file on the
device -- so a remote archive can be any size and is never downloaded whole. Spec versions 3 and 2
are read (v2 is deprecated upstream but still found); version 1 is refused. Offline extracts are
written as v3.

- **Raster archives** (PNG, JPEG, WebP) are shown with `PMTilesRasterLayer` on every map: the tiles
  are handed to the map through MapConductor's local tile server, as they are stored.
- **Vector archives** (MVT) are drawn with `VectorTileLayer` from `android-vectortile`, whose style
  names the archive with a `pmtiles://` URL. `android-vectortile` uses this module to read it.

## Raster layer

```kotlin
MapView(state = mapViewState) {
    PMTilesRasterLayer(url = "https://example.com/imagery.pmtiles")
}
```

`url` is an `http(s)://` URL, a `file://` URL or a path on the device. The layer reads the
archive's header for its zoom range, its metadata for the attribution (unless `attribution` is
given), and a tile for its size (unless `tileSize` is given).

## Vector archives

Name the archive in the style the way MapLibre does, and draw it with `VectorTileLayer`:

```json
"sources": {
  "protomaps": { "type": "vector", "url": "pmtiles://https://example.com/basemap.pmtiles" }
}
```

`"tiles": ["pmtiles://<archive>/{z}/{x}/{y}"]` works too. The source's zoom range and bounds come
from the archive's header unless the style sets them. On maps that draw a style themselves
(`asBasemap = true` on MapLibre or Mapbox) the archive's tiles are served to the map from the local
tile server, so the same style works on every map.

## Reading an archive directly

```kotlin
val archive = PMTilesArchive.open("https://example.com/basemap.pmtiles") // does I/O
val header = archive.header
val tile: ByteArray? = archive.getTile(z = 14, x = 14552, y = 6451) // decompressed; null = no tile
archive.close()
```

Reads that fail throw `IOException` (try again later); a missing tile is `null`. A remote archive
replaced on the server is noticed through its ETag and its directories are read again.

Directory and tile compression: none and gzip. Brotli and Zstandard archives are refused with a
message.

## Installation

Inside the MapConductor SDK repository:

```kotlin
dependencies {
    implementation(project(":android-pmtiles"))
}
```

Published artifact: `com.mapconductor:pmtiles`.

## Tests

```bash
./gradlew :android-pmtiles:testDebugUnitTest
# Compare every tile of a real archive with its MBTiles twin (directory holding
# school.pmtiles and school-expected.txt):
./gradlew :android-pmtiles:testDebugUnitTest -Ppmtiles.fixture=<dir>
# Read a remote archive with leaf directories over HTTP Range:
./gradlew :android-pmtiles:testDebugUnitTest -Ppmtiles.remote=<url>
```
