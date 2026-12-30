package dev.cathode.launcher.data

import dev.cathode.launcher.model.LauncherFeedParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Loopback-only HTTP client for the Bridge's read-only launcher feed listener (127.0.0.1:8766).
 * Uses built-in HttpURLConnection, disables redirects, enforces host/port/path validation,
 * and caps response sizes.
 */
class FeedClient(
    private val port: Int = DEFAULT_PORT,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
) {
    sealed class FeedResult {
        data class Ok(val json: String, val etag: String?) : FeedResult()
        data object NotModified : FeedResult()
        data class Error(val reason: String) : FeedResult()
    }

    sealed class ArtResult {
        data class Ok(val jpegBytes: ByteArray) : ArtResult()
        data object NotFound : ArtResult()
        data class Error(val reason: String) : ArtResult()
    }

    fun feedUrl(): URL = validateLoopbackUrl("http://$LOOPBACK_HOST:$port/launcher/feed", port)
        ?: error("Invalid loopback feed URL")

    fun artUrl(artId: String): URL? {
        if (!LauncherFeedParser.ID_REGEX.matches(artId)) return null
        return validateLoopbackUrl("http://$LOOPBACK_HOST:$port/launcher/art/$artId", port)
    }

    fun fetchFeed(ifNoneMatch: String? = null): FeedResult {
        val url = feedUrl()
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnection(url, "application/json", ifNoneMatch)
            val code = conn.responseCode
            when {
                code == HttpURLConnection.HTTP_NOT_MODIFIED -> FeedResult.NotModified
                code in 300..399 -> FeedResult.Error("redirect_rejected")
                code == HttpURLConnection.HTTP_OK -> {
                    val bytes = readBounded(conn.inputStream, MAX_FEED_BYTES)
                        ?: return FeedResult.Error("response_too_large")
                    val etag = conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_ETAG_LENGTH }
                    FeedResult.Ok(String(bytes, Charsets.UTF_8), etag)
                }
                else -> FeedResult.Error("http_$code")
            }
        } catch (e: IOException) {
            FeedResult.Error(e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    fun fetchArtwork(artId: String): ArtResult {
        val url = artUrl(artId) ?: return ArtResult.Error("invalid_art_id")
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnection(url, "image/jpeg", null)
            val code = conn.responseCode
            when {
                code == HttpURLConnection.HTTP_NOT_FOUND -> ArtResult.NotFound
                code in 300..399 -> ArtResult.Error("redirect_rejected")
                code == HttpURLConnection.HTTP_OK -> {
                    val contentLength = conn.contentLengthLong
                    if (contentLength > MAX_ART_BYTES) return ArtResult.Error("artwork_too_large")
                    val bytes = readBounded(conn.inputStream, MAX_ART_BYTES)
                        ?: return ArtResult.Error("artwork_too_large")
                    if (!isJpeg(bytes)) return ArtResult.Error("artwork_not_jpeg")
                    ArtResult.Ok(bytes)
                }
                else -> ArtResult.Error("http_$code")
            }
        } catch (e: IOException) {
            ArtResult.Error(e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    private fun openConnection(url: URL, accept: String, ifNoneMatch: String?): HttpURLConnection {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", accept)
            if (ifNoneMatch != null) {
                setRequestProperty("If-None-Match", ifNoneMatch)
            }
        }
        return conn
    }

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 8766
        const val DEFAULT_CONNECT_TIMEOUT_MS = 1500
        const val DEFAULT_READ_TIMEOUT_MS = 2500
        const val MAX_FEED_BYTES = StrictJson.MAX_LENGTH
        const val MAX_ART_BYTES = 384 * 1024
        const val MAX_ETAG_LENGTH = 128

        fun validateLoopbackUrl(raw: String, expectedPort: Int = DEFAULT_PORT): URL? {
            val uri = try {
                URI(raw)
            } catch (_: Exception) {
                return null
            }
            if (uri.scheme != "http") return null
            if (uri.rawUserInfo != null) return null
            if (uri.host != LOOPBACK_HOST) return null
            if (uri.port != expectedPort) return null
            if (uri.rawQuery != null || uri.rawFragment != null) return null
            val path = uri.rawPath ?: return null
            val allowedPath = path == "/launcher/feed" || (
                path.startsWith("/launcher/art/") &&
                    LauncherFeedParser.ID_REGEX.matches(path.removePrefix("/launcher/art/"))
                )
            if (!allowedPath) return null
            return try {
                uri.toURL()
            } catch (_: Exception) {
                null
            }
        }

        fun isJpeg(bytes: ByteArray): Boolean =
            bytes.size > 4 &&
                bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xD8.toByte() &&
                bytes[2] == 0xFF.toByte()

        fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
            input.use { stream ->
                val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = stream.read(buf)
                    if (read == -1) break
                    total += read
                    if (total > maxBytes) return null
                    out.write(buf, 0, read)
                }
                return out.toByteArray()
            }
        }
    }
}
