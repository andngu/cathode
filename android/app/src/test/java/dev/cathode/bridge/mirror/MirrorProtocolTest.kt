package dev.cathode.bridge.mirror

import dev.cathode.bridge.accessibility.ScreenshotOutcome
import dev.cathode.bridge.model.AccessibilityBridgeEvent
import dev.cathode.bridge.model.MirrorStartRequestDto
import dev.cathode.bridge.model.MirrorStartResponseDto
import dev.cathode.bridge.model.MirrorTvStartRequestDto
import dev.cathode.bridge.model.NodeAction
import dev.cathode.bridge.model.PlaybackStateDto
import dev.cathode.bridge.model.TapResponseDto
import dev.cathode.bridge.model.TreeNodeDto
import dev.cathode.bridge.server.BridgeBackend
import dev.cathode.bridge.server.configureBridgeModule
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorProtocolTest {

    private val testToken = "0123456789abcdef0123456789abcdef"

    @Test
    fun headerEncodeAndParseRoundTrip() {
        val raw = MirrorProtocol.encodeHeader(
            kind = MirrorProtocol.KIND_VIDEO_KEYFRAME,
            flags = MirrorProtocol.FLAG_CODEC_HEVC,
            ptsUs = 123_456_789_012L,
            payloadLen = 65_536,
        )
        assertEquals(MirrorProtocol.HEADER_BYTES, raw.size)
        val parsed = MirrorProtocol.parseHeader(raw)
        assertNotNull(parsed)
        parsed!!
        assertEquals(MirrorProtocol.KIND_VIDEO_KEYFRAME, parsed.kind)
        assertEquals(MirrorProtocol.FLAG_CODEC_HEVC, parsed.flags)
        assertEquals(123_456_789_012L, parsed.ptsUs)
        assertEquals(65_536, parsed.payloadLen)

        val audioCfgRaw = MirrorProtocol.encodeHeader(MirrorProtocol.KIND_AUDIO_CONFIG, MirrorProtocol.FLAG_AUDIO_PCM16, 0L, 4)
        val audioCfg = MirrorProtocol.parseHeader(audioCfgRaw)
        assertNotNull(audioCfg)
        assertEquals(MirrorProtocol.KIND_AUDIO_CONFIG, audioCfg!!.kind)
        assertEquals(MirrorProtocol.FLAG_AUDIO_PCM16, audioCfg.flags)

        val audioRaw = MirrorProtocol.encodeHeader(MirrorProtocol.KIND_AUDIO_FRAME, MirrorProtocol.FLAG_AUDIO_PCM16, 987_654L, 1920)
        val audio = MirrorProtocol.parseHeader(audioRaw)
        assertNotNull(audio)
        assertEquals(MirrorProtocol.KIND_AUDIO_FRAME, audio!!.kind)
        assertEquals(MirrorProtocol.FLAG_AUDIO_PCM16, audio.flags)
        assertEquals(987_654L, audio.ptsUs)
        assertEquals(1920, audio.payloadLen)
    }

    @Test
    fun headerRejectsBadMagicVersionKindAndSize() {
        val valid = MirrorProtocol.encodeHeader(MirrorProtocol.KIND_PING, 0, 42L, 0)
        assertNull(MirrorProtocol.parseHeader(ByteArray(19)))

        val badMagic = valid.copyOf().also { it[0] = 'X'.code.toByte() }
        assertNull(MirrorProtocol.parseHeader(badMagic))

        val badVersion = valid.copyOf().also { it[4] = 2 }
        assertNull(MirrorProtocol.parseHeader(badVersion))

        val badKind = valid.copyOf().also { it[5] = 99 }
        assertNull(MirrorProtocol.parseHeader(badKind))

        val oversized = valid.copyOf().also {
            it[16] = 0x01
            it[17] = 0x00
            it[18] = 0x00
            it[19] = 0x00
        }
        assertNull(MirrorProtocol.parseHeader(oversized))
    }

    @Test
    fun startValidatorAcceptsValidAndRejectsInvalidRequests() {
        val avc = MirrorStartValidator.validate(MirrorStartRequestDto("avc", 1920, 1080, 60))
        assertNotNull(avc)
        assertEquals("avc", avc!!.codec)
        assertEquals("video/avc", avc.mimeType)

        val hevc = MirrorStartValidator.validate(MirrorStartRequestDto("H265", 3840, 2160, 30))
        assertNotNull(hevc)
        assertEquals("hevc", hevc!!.codec)
        assertEquals("video/hevc", hevc.mimeType)

        val vp9 = MirrorStartValidator.validate(MirrorStartRequestDto("vp9", 3840, 2160, 60))
        assertNotNull(vp9)
        assertEquals("vp9", vp9!!.codec)
        assertEquals("video/x-vnd.on2.vp9", vp9.mimeType)

        val av1 = MirrorStartValidator.validate(MirrorStartRequestDto("av1", 3840, 2160, 60))
        assertNotNull(av1)
        assertEquals("av1", av1!!.codec)
        assertEquals("video/av01", av1.mimeType)

        assertNull(MirrorStartValidator.validate(MirrorStartRequestDto("vp8", 1920, 1080, 60)))
        assertNull(MirrorStartValidator.validate(MirrorStartRequestDto("avc", 100, 1080, 60)))
        assertNull(MirrorStartValidator.validate(MirrorStartRequestDto("avc", 1920, 4000, 60)))
        assertNull(MirrorStartValidator.validate(MirrorStartRequestDto("avc", 1920, 1080, 5)))
    }

    @Test
    fun splitLeadingAnnexBConfigSplitsHevcVpsSpsPpsBeforeIdr() {
        val vps = byteArrayOf(0, 0, 0, 1, 0x40, 0x01, 0x0C, 0x01)
        val sps = byteArrayOf(0, 0, 0, 1, 0x42, 0x01, 0x01, 0x01)
        val pps = byteArrayOf(0, 0, 0, 1, 0x44, 0x01, 0xC0.toByte(), 0xF3.toByte())
        val idr = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0xAF.toByte(), 0x80.toByte())
        val combined = vps + sps + pps + idr
        assertEquals(vps.size + sps.size + pps.size, MirrorProtocol.splitLeadingAnnexBConfig(combined, combined.size, isHevc = true))
        assertEquals(0, MirrorProtocol.splitLeadingAnnexBConfig(idr, idr.size, isHevc = true))
    }

    @Test
    fun mirrorRoutesRequireAuthAndValidatePayload() = testApplication {
        var started: ValidatedMirrorStart? = null
        var stopped = false

        val backend = object : BridgeBackend {
            override suspend fun getTree(focusOnly: Boolean, afterKey: Boolean): List<TreeNodeDto> = emptyList()
            override suspend fun performAction(id: String, action: NodeAction, value: Float?): Boolean = false
            override suspend fun launchApp(target: String): Boolean = false
            override suspend fun captureScreenshot(maxWidth: Int?): ScreenshotOutcome =
                ScreenshotOutcome.Unavailable("unused")
            override suspend fun getPlayback(): PlaybackStateDto = PlaybackStateDto(available = false)
            override suspend fun seekTo(positionMs: Long): Boolean = false
            override suspend fun startMirror(config: ValidatedMirrorStart): MirrorStartResponseDto {
                started = config
                return MirrorStartResponseDto(ok = true, port = 41234, token = "0123456789abcdef0123456789abcdef")
            }
            override suspend fun stopMirror(): Boolean {
                stopped = true
                return true
            }
            override val events: SharedFlow<AccessibilityBridgeEvent> = MutableSharedFlow()
        }

        application {
            configureBridgeModule(
                backend = backend,
                tokenProvider = { testToken },
                feedStore = null,
            )
        }

        val unauth = client.post("/mirror/start") {
            contentType(ContentType.Application.Json)
            setBody("""{"codec":"avc","width":1920,"height":1080,"fps":60}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)
        assertNull(started)

        val bad = client.post("/mirror/start") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
            contentType(ContentType.Application.Json)
            setBody("""{"codec":"bad","width":1920,"height":1080,"fps":60}""")
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertNull(started)

        val ok = client.post("/mirror/start") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
            contentType(ContentType.Application.Json)
            setBody("""{"codec":"avc","width":1920,"height":1080,"fps":60}""")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertTrue(ok.bodyAsText().contains("41234"))
        assertEquals(1920, started?.width)

        val stop = client.post("/mirror/stop") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
        }
        assertEquals(HttpStatusCode.OK, stop.status)
        assertTrue(stopped)
    }

    @Test
    fun splitLeadingAnnexBConfigSplitsSpsPpsBeforeIdr() {
        val sps4 = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F)
        val pps4 = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idr4 = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
        val combined4 = sps4 + pps4 + idr4
        assertEquals(sps4.size + pps4.size, MirrorProtocol.splitLeadingAnnexBConfig(combined4, combined4.size))

        val sps3 = byteArrayOf(0, 0, 1, 0x67, 0x42, 0x00, 0x1F)
        val pps3 = byteArrayOf(0, 0, 1, 0x68, 0xCE.toByte(), 0x3C)
        val idr3 = byteArrayOf(0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        val combined3 = sps3 + pps3 + idr3
        assertEquals(sps3.size + pps3.size, MirrorProtocol.splitLeadingAnnexBConfig(combined3, combined3.size))

        assertEquals(0, MirrorProtocol.splitLeadingAnnexBConfig(idr4, idr4.size))
        val cfgOnly = sps4 + pps4
        assertEquals(0, MirrorProtocol.splitLeadingAnnexBConfig(cfgOnly, cfgOnly.size))
    }

    @Test
    fun tvStartValidatorAndAlignTo16() {
        val avc = MirrorTvStartValidator.validate(MirrorTvStartRequestDto("avc", 1920, 1080, 60, 16_000_000))
        assertNotNull(avc)
        assertEquals("avc", avc!!.codec)
        assertEquals("video/avc", avc.mimeType)
        assertEquals(16_000_000, avc.bitrateBps)
        assertTrue(avc.audio)

        val noAudio = MirrorTvStartValidator.validate(MirrorTvStartRequestDto("avc", 1280, 720, 60, 8_000_000, audio = false))
        assertNotNull(noAudio)
        assertEquals(false, noAudio!!.audio)

        val hevc = MirrorTvStartValidator.validate(MirrorTvStartRequestDto("h265", 1280, 720, 60, 10_000_000))
        assertNotNull(hevc)
        assertEquals("hevc", hevc!!.codec)
        assertEquals("video/hevc", hevc.mimeType)

        assertNull(MirrorTvStartValidator.validate(MirrorTvStartRequestDto("hevc", 1280, 720, 60, 12_000_000)))
        assertNull(MirrorTvStartValidator.validate(MirrorTvStartRequestDto("vp9", 1280, 720, 60, 8_000_000)))
        assertNull(MirrorTvStartValidator.validate(MirrorTvStartRequestDto("avc", 2560, 1440, 60, 8_000_000)))
        assertNull(MirrorTvStartValidator.validate(MirrorTvStartRequestDto("avc", 1280, 720, 120, 8_000_000)))
        assertNull(MirrorTvStartValidator.validate(MirrorTvStartRequestDto("avc", 1280, 720, 60, 100_000)))

        assertEquals(1072, MirrorTvStartValidator.alignTo16(1080, 240, 1088))
        assertEquals(720, MirrorTvStartValidator.alignTo16(720, 240, 1088))
        assertEquals(1920, MirrorTvStartValidator.alignTo16(1920, 320, 1920))
    }

    @Test
    fun mirrorTvRoutesRequireAuthAndValidatePayload() = testApplication {
        var started: ValidatedMirrorTvStart? = null
        var stopped = false

        val backend = object : BridgeBackend {
            override suspend fun getTree(focusOnly: Boolean, afterKey: Boolean): List<TreeNodeDto> = emptyList()
            override suspend fun performAction(id: String, action: NodeAction, value: Float?): Boolean = false
            override suspend fun launchApp(target: String): Boolean = false
            override suspend fun captureScreenshot(maxWidth: Int?): ScreenshotOutcome =
                ScreenshotOutcome.Unavailable("unused")
            override suspend fun getPlayback(): PlaybackStateDto = PlaybackStateDto(available = false)
            override suspend fun seekTo(positionMs: Long): Boolean = false
            override suspend fun startTvMirror(config: ValidatedMirrorTvStart): MirrorStartResponseDto {
                started = config
                return MirrorStartResponseDto(ok = true, port = 43210, token = "fedcba9876543210fedcba9876543210")
            }
            override suspend fun stopTvMirror(): Boolean {
                stopped = true
                return true
            }
            override val events: SharedFlow<AccessibilityBridgeEvent> = MutableSharedFlow()
        }

        application {
            configureBridgeModule(
                backend = backend,
                tokenProvider = { testToken },
                feedStore = null,
            )
        }

        val unauth = client.post("/mirror/tv/start") {
            contentType(ContentType.Application.Json)
            setBody("""{"codec":"avc","width":1280,"height":720,"fps":60,"bitrate_bps":8000000}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)
        assertNull(started)

        val bad = client.post("/mirror/tv/start") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
            contentType(ContentType.Application.Json)
            setBody("""{"codec":"hevc","width":1280,"height":720,"fps":60,"bitrate_bps":15000000}""")
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertNull(started)

        val ok = client.post("/mirror/tv/start") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
            contentType(ContentType.Application.Json)
            setBody("""{"codec":"avc","width":1280,"height":720,"fps":60,"bitrate_bps":8000000}""")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertTrue(ok.bodyAsText().contains("43210"))
        assertEquals(1280, started?.width)
        assertEquals(8_000_000, started?.bitrateBps)

        val stop = client.post("/mirror/tv/stop") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
        }
        assertEquals(HttpStatusCode.OK, stop.status)
        assertTrue(stopped)
    }

    @Test
    fun tapRouteRequiresAuthAndValidatesCoordinates() = testApplication {
        var lastTap: Pair<Float, Float>? = null

        val backend = object : BridgeBackend {
            override suspend fun getTree(focusOnly: Boolean, afterKey: Boolean): List<TreeNodeDto> = emptyList()
            override suspend fun performAction(id: String, action: NodeAction, value: Float?): Boolean = false
            override suspend fun launchApp(target: String): Boolean = false
            override suspend fun captureScreenshot(maxWidth: Int?): ScreenshotOutcome =
                ScreenshotOutcome.Unavailable("unused")
            override suspend fun getPlayback(): PlaybackStateDto = PlaybackStateDto(available = false)
            override suspend fun seekTo(positionMs: Long): Boolean = false
            override suspend fun performTap(xNorm: Float, yNorm: Float): TapResponseDto {
                lastTap = xNorm to yNorm
                return TapResponseDto(ok = true)
            }
            override val events: SharedFlow<AccessibilityBridgeEvent> = MutableSharedFlow()
        }

        application {
            configureBridgeModule(
                backend = backend,
                tokenProvider = { testToken },
                feedStore = null,
            )
        }

        val unauth = client.post("/tap") {
            contentType(ContentType.Application.Json)
            setBody("""{"x":0.5,"y":0.5}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)
        assertNull(lastTap)

        val outOfRangeX = client.post("/tap") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
            contentType(ContentType.Application.Json)
            setBody("""{"x":1.5,"y":0.5}""")
        }
        assertEquals(HttpStatusCode.BadRequest, outOfRangeX.status)
        assertNull(lastTap)

        val outOfRangeY = client.post("/tap") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
            contentType(ContentType.Application.Json)
            setBody("""{"x":0.5,"y":-0.1}""")
        }
        assertEquals(HttpStatusCode.BadRequest, outOfRangeY.status)
        assertNull(lastTap)

        val ok = client.post("/tap") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
            contentType(ContentType.Application.Json)
            setBody("""{"x":0.5,"y":0.5}""")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertTrue(ok.bodyAsText().contains("\"ok\":true"))
        assertEquals(0.5f to 0.5f, lastTap)
    }
}
