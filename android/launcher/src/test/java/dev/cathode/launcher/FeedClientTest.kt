package dev.cathode.launcher

import dev.cathode.launcher.data.FeedClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class FeedClientTest {

    private lateinit var serverSocket: ServerSocket
    private val serverExecutor = Executors.newSingleThreadExecutor()
    private var port: Int = 0
    private val lastIfNoneMatch = AtomicReference<String?>(null)
    private val sampleJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)

    @Before
    fun setUp() {
        serverSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        port = serverSocket.localPort

        serverExecutor.execute {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                }
                socket.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                    val requestLine = reader.readLine() ?: return@use
                    val path = requestLine.split(' ').getOrNull(1) ?: ""
                    val headers = HashMap<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            headers[line.substring(0, colon).trim().lowercase()] =
                                line.substring(colon + 1).trim()
                        }
                    }

                    val out = s.getOutputStream()
                    fun writeResponse(status: String, extraHeaders: List<String> = emptyList(), body: ByteArray = ByteArray(0)) {
                        val sb = StringBuilder()
                        sb.append("HTTP/1.1 ").append(status).append("\r\n")
                        for (h in extraHeaders) sb.append(h).append("\r\n")
                        sb.append("Content-Length: ").append(body.size).append("\r\n")
                        sb.append("Connection: close\r\n\r\n")
                        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                        if (body.isNotEmpty()) out.write(body)
                        out.flush()
                    }

                    when (path) {
                        "/launcher/feed" -> {
                            val inm = headers["if-none-match"]
                            lastIfNoneMatch.set(inm)
                            when (inm) {
                                "\"etag-1\"" -> writeResponse("304 Not Modified")
                                "\"redirect\"" -> writeResponse(
                                    "302 Found",
                                    listOf("Location: http://127.0.0.1:$port/launcher/art/good_art"),
                                )
                                "\"huge\"" -> writeResponse(
                                    "200 OK",
                                    listOf("Content-Type: application/json"),
                                    ByteArray(FeedClient.MAX_FEED_BYTES + 16) { 'a'.code.toByte() },
                                )
                                else -> {
                                    val body = """{"version":1,"updated_at_ms":42,"continue_watching":[],"upcoming_calendar":[]}"""
                                        .toByteArray(Charsets.UTF_8)
                                    writeResponse(
                                        "200 OK",
                                        listOf("ETag: \"etag-1\"", "Content-Type: application/json"),
                                        body,
                                    )
                                }
                            }
                        }
                        "/launcher/art/good_art" -> writeResponse(
                            "200 OK",
                            listOf("Content-Type: image/jpeg"),
                            sampleJpeg,
                        )
                        "/launcher/art/not_jpeg" -> writeResponse(
                            "200 OK",
                            listOf("Content-Type: image/png"),
                            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A),
                        )
                        "/launcher/art/missing" -> writeResponse("404 Not Found")
                        else -> writeResponse("404 Not Found")
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        serverSocket.close()
        serverExecutor.shutdownNow()
    }

    @Test
    fun validatesLoopbackUrlsStrictly() {
        assertNotNull(FeedClient.validateLoopbackUrl("http://127.0.0.1:8766/launcher/feed"))
        assertNotNull(FeedClient.validateLoopbackUrl("http://127.0.0.1:8766/launcher/art/abc_123-Z"))

        assertNull(FeedClient.validateLoopbackUrl("https://127.0.0.1:8766/launcher/feed"))
        assertNull(FeedClient.validateLoopbackUrl("http://localhost:8766/launcher/feed"))
        assertNull(FeedClient.validateLoopbackUrl("http://example.com:8766/launcher/feed"))
        assertNull(FeedClient.validateLoopbackUrl("http://127.0.0.1:9999/launcher/feed"))
        assertNull(FeedClient.validateLoopbackUrl("http://user@127.0.0.1:8766/launcher/feed"))
        assertNull(FeedClient.validateLoopbackUrl("http://127.0.0.1:8766/launcher/feed?x=1"))
        assertNull(FeedClient.validateLoopbackUrl("http://127.0.0.1:8766/launcher/feed#frag"))
        assertNull(FeedClient.validateLoopbackUrl("http://127.0.0.1:8766/launcher/art/../feed"))
        assertNull(FeedClient.validateLoopbackUrl("http://127.0.0.1:8766/other"))
    }

    @Test
    fun fetchesFeedHandlesEtagRejectsRedirectsAndEnforcesSizeLimit() {
        val client = FeedClient(port = port)

        val ok = client.fetchFeed()
        assertTrue(ok is FeedClient.FeedResult.Ok)
        ok as FeedClient.FeedResult.Ok
        assertEquals("\"etag-1\"", ok.etag)
        assertTrue(ok.json.contains("\"updated_at_ms\":42"))

        val notMod = client.fetchFeed(ifNoneMatch = "\"etag-1\"")
        assertEquals(FeedClient.FeedResult.NotModified, notMod)
        assertEquals("\"etag-1\"", lastIfNoneMatch.get())

        val redirect = client.fetchFeed(ifNoneMatch = "\"redirect\"")
        assertEquals(FeedClient.FeedResult.Error("redirect_rejected"), redirect)

        val huge = client.fetchFeed(ifNoneMatch = "\"huge\"")
        assertEquals(FeedClient.FeedResult.Error("response_too_large"), huge)
    }

    @Test
    fun fetchesValidJpegAndRejectsInvalidOrMissingArtwork() {
        val client = FeedClient(port = port)

        val ok = client.fetchArtwork("good_art")
        assertTrue(ok is FeedClient.ArtResult.Ok)
        assertArrayEquals(sampleJpeg, (ok as FeedClient.ArtResult.Ok).jpegBytes)

        assertEquals(FeedClient.ArtResult.Error("artwork_not_jpeg"), client.fetchArtwork("not_jpeg"))
        assertEquals(FeedClient.ArtResult.NotFound, client.fetchArtwork("missing"))
        assertEquals(FeedClient.ArtResult.Error("invalid_art_id"), client.fetchArtwork("../secret"))
    }

    @Test
    fun checksJpegMagicAndBoundedStreamReading() {
        assertTrue(FeedClient.isJpeg(sampleJpeg))
        assertFalse(FeedClient.isJpeg(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        assertFalse(FeedClient.isJpeg(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)))

        val data = ByteArray(100) { it.toByte() }
        assertArrayEquals(data, FeedClient.readBounded(ByteArrayInputStream(data), 100))
        assertNull(FeedClient.readBounded(ByteArrayInputStream(data), 99))
    }
}
