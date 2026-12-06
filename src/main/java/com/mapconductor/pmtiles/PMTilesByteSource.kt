package com.mapconductor.pmtiles

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Where the bytes of an archive come from: a range of it at a time.
 *
 * An archive is read in pieces -- the header and root directory once, then a
 * leaf directory or a tile per request -- so a source never has to hold the
 * whole file. Implement it to read through the app's own HTTP stack.
 */
interface PMTilesByteSource : Closeable {
    /** Identifies the archive, for caches shared between sources. */
    val key: String

    /**
     * Reads [length] bytes starting at [offset].
     *
     * @throws IOException when the bytes cannot be read now; callers treat
     *   that as "try again", not as "no such tile"
     */
    fun read(
        offset: Long,
        length: Int,
    ): ByteArray

    override fun close() {}

    companion object {
        /**
         * A source for [location]: an `http(s)://` URL, a `file://` URL, or a
         * path on the device.
         *
         * @param headers sent with every HTTP request, for auth tokens
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            location: String,
            headers: Map<String, String> = emptyMap(),
        ): PMTilesByteSource =
            when {
                location.startsWith("http://") || location.startsWith("https://") ->
                    HttpRangeSource(location, headers)
                location.startsWith("file://") -> FileSource(File(URL(location).toURI()))
                else -> FileSource(File(location))
            }
    }
}

/** Reads an archive on the device. */
class FileSource(
    private val file: File,
) : PMTilesByteSource {
    override val key: String = file.absolutePath

    private val lock = Any()
    private var handle: RandomAccessFile? = null

    override fun read(
        offset: Long,
        length: Int,
    ): ByteArray =
        synchronized(lock) {
            val raf = handle ?: RandomAccessFile(file, "r").also { handle = it }
            if (offset >= raf.length()) return ByteArray(0)
            val available = minOf(length.toLong(), raf.length() - offset).toInt()
            val bytes = ByteArray(available)
            raf.seek(offset)
            raf.readFully(bytes)
            bytes
        }

    override fun close() {
        synchronized(lock) {
            handle?.close()
            handle = null
        }
    }
}

/**
 * Reads an archive over HTTP with `Range` requests.
 *
 * The server has to honour ranges -- most object stores and CDNs do. One that
 * answers 200 with the whole file is refused rather than downloaded: a
 * basemap archive is tens of gigabytes.
 */
class HttpRangeSource
    @JvmOverloads
    constructor(
        private val url: String,
        private val headers: Map<String, String> = emptyMap(),
        private val connectTimeoutMs: Int = 15_000,
        private val readTimeoutMs: Int = 15_000,
    ) : PMTilesByteSource {
        override val key: String = url

        /**
         * The archive's ETag from the first answer. Later reads ask for the
         * same version with `If-Match`, so a file replaced on the server is
         * noticed rather than read as a mixture of the two.
         */
        @Volatile
        private var etag: String? = null

        /** Starts over with whatever version the server has now. */
        internal fun forgetVersion() {
            etag = null
        }

        override fun read(
            offset: Long,
            length: Int,
        ): ByteArray {
            if (length <= 0) return ByteArray(0)
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                connection.setRequestProperty("Range", "bytes=$offset-${offset + length - 1}")
                // The ranges are compressed already (or are images); asking
                // for gzip only makes some servers drop Range.
                connection.setRequestProperty("Accept-Encoding", "identity")
                etag?.let { connection.setRequestProperty("If-Match", it) }
                when (val status = connection.responseCode) {
                    HttpURLConnection.HTTP_PARTIAL -> {
                        if (etag == null) etag = connection.getHeaderField("ETag")?.takeIf { !it.startsWith("W/") }
                        return connection.inputStream.use { it.readBytes() }
                    }
                    HttpURLConnection.HTTP_OK -> {
                        // A file shorter than the range asked for comes back
                        // whole from some servers; anything longer means the
                        // server ignored the range.
                        val total = connection.contentLengthLong
                        if (total in 0..(offset + length)) {
                            val all = connection.inputStream.use { it.readBytes() }
                            if (offset >= all.size) return ByteArray(0)
                            return all.copyOfRange(offset.toInt(), minOf(all.size, (offset + length).toInt()))
                        }
                        throw IOException("$url does not support HTTP Range requests")
                    }
                    416 -> return ByteArray(0)
                    HttpURLConnection.HTTP_PRECON_FAILED ->
                        throw PMTilesChangedException("$url changed on the server while it was being read")
                    else -> throw IOException("HTTP $status for $url")
                }
            } finally {
                connection.disconnect()
            }
        }
    }

/** The archive on the server is no longer the one whose directories were read. */
class PMTilesChangedException(
    message: String,
) : IOException(message)
