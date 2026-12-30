package dev.cathode.bridge.accessibility

import dev.cathode.bridge.model.AccessibilityBridgeEvent
import dev.cathode.bridge.model.NodeAction
import dev.cathode.bridge.model.OverlayRequestDto
import dev.cathode.bridge.model.PlaybackStateDto
import dev.cathode.bridge.model.TreeNodeDto
import dev.cathode.bridge.server.BridgeBackend
import dev.cathode.bridge.server.configureBridgeModule
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoodnightOverlayTest {

    private val testToken = "0123456789abcdef0123456789abcdef"

    @Test
    fun validatorClampsBoundsAndStripsControlCharacters() {
        val state = OverlayRequestValidator.validate(
            OverlayRequestDto(
                visible = true,
                title = "Good\nnight\t",
                status = "Charting\r\nNuvio Search…",
                step = 999,
                total = 6,
                progress = 1.5f,
                hint = "Press any\u0007 button",
                ttlMs = 1_000L,
            ),
        )
        assertNotNull(state)
        state!!
        assertTrue(state.visible)
        assertEquals("Goodnight", state.title)
        assertEquals("ChartingNuvio Search…", state.status)
        assertEquals(OverlayRequestValidator.MAX_STEPS, state.step)
        assertEquals(6, state.total)
        assertEquals(1.0f, state.progress, 0.001f)
        assertEquals("Press any button", state.hint)
        assertEquals(OverlayRequestValidator.MIN_TTL_MS, state.ttlMs)
    }

    @Test
    fun validatorDerivesProgressFromStepAndTotalWhenOmitted() {
        val state = OverlayRequestValidator.validate(
            OverlayRequestDto(visible = true, step = 3, total = 6),
        )
        assertNotNull(state)
        assertEquals(0.5f, state!!.progress, 0.001f)
        assertEquals(GoodnightOverlayView.DEFAULT_TITLE, state.title)
        assertEquals(GoodnightOverlayView.DEFAULT_STATUS, state.status)
        assertEquals(GoodnightOverlayView.DEFAULT_HINT, state.hint)
        assertEquals(OverlayRequestValidator.DEFAULT_TTL_MS, state.ttlMs)
    }

    @Test
    fun validatorRejectsNonFiniteProgress() {
        assertNull(OverlayRequestValidator.validate(OverlayRequestDto(visible = true, progress = Float.NaN)))
        assertNull(OverlayRequestValidator.validate(OverlayRequestDto(visible = true, progress = Float.POSITIVE_INFINITY)))
    }

    @Test
    fun overlayRouteRequiresBearerAuthAndForwardsValidatedState() = testApplication {
        val received = mutableListOf<ValidatedOverlayState>()
        val backend = object : BridgeBackend {
            override suspend fun getTree(focusOnly: Boolean, afterKey: Boolean): List<TreeNodeDto> = emptyList()
            override suspend fun performAction(id: String, action: NodeAction, value: Float?): Boolean = false
            override suspend fun launchApp(target: String): Boolean = false
            override suspend fun captureScreenshot(maxWidth: Int?): ScreenshotOutcome =
                ScreenshotOutcome.Unavailable("unused")
            override suspend fun getPlayback(): PlaybackStateDto = PlaybackStateDto(available = false)
            override suspend fun seekTo(positionMs: Long): Boolean = false
            override suspend fun updateOverlay(state: ValidatedOverlayState): Boolean {
                received += state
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

        // Unauthenticated request rejected.
        val unauth = client.post("/overlay") {
            contentType(ContentType.Application.Json)
            setBody("""{"visible":true}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)
        assertTrue(received.isEmpty())

        // Valid show update accepted.
        val show = client.post("/overlay") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
            contentType(ContentType.Application.Json)
            setBody("""{"visible":true,"title":"Goodnight","status":"Charting Nuvio Search…","step":1,"total":6}""")
        }
        assertEquals(HttpStatusCode.OK, show.status)
        assertEquals(1, received.size)
        assertTrue(received[0].visible)
        assertEquals("Charting Nuvio Search…", received[0].status)
        assertEquals(1, received[0].step)
        assertEquals(6, received[0].total)

        // Valid hide update accepted.
        val hide = client.post("/overlay") {
            header(HttpHeaders.Authorization, "Bearer $testToken")
            contentType(ContentType.Application.Json)
            setBody("""{"visible":false}""")
        }
        assertEquals(HttpStatusCode.OK, hide.status)
        assertEquals(2, received.size)
        assertFalse(received[1].visible)
    }
}
