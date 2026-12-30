package dev.cathode.bridge.server

import dev.cathode.bridge.accessibility.EventHub
import dev.cathode.bridge.accessibility.ScreenshotCapturer
import dev.cathode.bridge.accessibility.ScreenshotOutcome
import dev.cathode.bridge.config.TokenGenerator
import dev.cathode.bridge.model.AccessibilityBridgeEvent
import dev.cathode.bridge.model.ActionResponseDto
import dev.cathode.bridge.model.AppInfoDto
import dev.cathode.bridge.model.IntentRequestDto
import dev.cathode.bridge.model.IntentResponseDto
import dev.cathode.bridge.model.NodeAction
import dev.cathode.bridge.model.PlaybackStateDto
import dev.cathode.bridge.model.ScreenshotResponseDto
import dev.cathode.bridge.model.TreeNodeDto
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BridgeHttpServerTest {

    private class FakeBackend : BridgeBackend {
        val eventHub = EventHub(contentChangedMinIntervalMs = 0L, clockMs = { 1_700_000_000_000L })
        var tree: List<TreeNodeDto> = listOf(
            TreeNodeDto(
                id = "g1-n0",
                label = "YouTube",
                role = "button",
                clickable = true,
                focusable = true,
                focused = false,
                visible = true,
                bounds = listOf(10, 20, 310, 220),
            ),
        )
        var actionHandler: (String, NodeAction, Float?) -> Boolean = { id, _, _ -> id == "g1-n0" }
        var actionDetailedHandler: ((String, NodeAction, Float?) -> ActionResponseDto)? = null
        var launchHandler: (String) -> Boolean = { pkg -> pkg == "com.stremio.one" }
        var appsHandler: (Boolean) -> List<AppInfoDto> = { includeAll ->
            listOfNotNull(
                AppInfoDto("com.nuvio.tv", "Nuvio", true, listOf("nuvio", "stremio")),
                if (includeAll) AppInfoDto("com.example.tool", "Tool", false, emptyList()) else null,
            )
        }
        var intentHandler: (IntentRequestDto) -> IntentResponseDto = { req ->
            IntentResponseDto(
                ok = true,
                resolvedPackage = req.packageName ?: "com.nuvio.tv",
                resolvedActivity = ".MainActivity",
                candidates = listOf("com.nuvio.tv", "com.stremio.one"),
            )
        }
        var screenshotHandler: (Int?) -> ScreenshotOutcome = { maxWidth ->
            ScreenshotOutcome.Success(
                dataBase64 = "ZmFrZS1qcGVnLXc=${maxWidth ?: "orig"}",
                mimeType = "image/jpeg",
            )
        }
        var playbackHandler: () -> PlaybackStateDto = {
            PlaybackStateDto(
                available = true,
                state = "playing",
                playing = true,
                positionMs = 45_000L,
                durationMs = 120_000L,
                title = "Sample Video",
                packageName = "com.google.android.youtube.tv",
            )
        }
        var seekHandler: (Long) -> Boolean = { true }

        var lastAfterKey = false
        override suspend fun getTree(focusOnly: Boolean, afterKey: Boolean): List<TreeNodeDto> {
            lastAfterKey = afterKey
            return if (focusOnly) tree.filter { it.focused } else tree
        }
        override suspend fun performAction(id: String, action: NodeAction, value: Float?): Boolean = actionHandler(id, action, value)
        override suspend fun performActionDetailed(id: String, action: NodeAction, value: Float?): ActionResponseDto =
            actionDetailedHandler?.invoke(id, action, value) ?: ActionResponseDto(ok = performAction(id, action, value))
        override suspend fun launchApp(target: String): Boolean = launchHandler(target)
        override suspend fun getApps(includeAll: Boolean): List<AppInfoDto> = appsHandler(includeAll)
        override suspend fun launchIntent(request: IntentRequestDto): IntentResponseDto = intentHandler(request)
        override suspend fun captureScreenshot(maxWidth: Int?): ScreenshotOutcome = screenshotHandler(maxWidth)
        override suspend fun getPlayback(): PlaybackStateDto = playbackHandler()
        override suspend fun seekTo(positionMs: Long): Boolean = seekHandler(positionMs)
        override val events: SharedFlow<AccessibilityBridgeEvent> = eventHub.events
    }

    private val token = TokenGenerator.generate()

    @Test
    fun requiresBearerAuthOnEveryHttpAndWebSocketRoute() = testApplication {
        val backend = FakeBackend()
        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        // Unauthenticated requests to every route (including unknown routes) must get 401.
        val treeResp = client.get("/tree")
        assertEquals(HttpStatusCode.Unauthorized, treeResp.status)
        assertTrue(treeResp.headers[HttpHeaders.WWWAuthenticate]?.startsWith("Bearer") == true)

        val actionResp = client.post("/action") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer wrong-token-value-12345678901234567890")
            setBody("""{"id":"g1-n0","action":"click"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, actionResp.status)

        val screenshotResp = client.get("/screenshot?max_width=640")
        assertEquals(HttpStatusCode.Unauthorized, screenshotResp.status)

        val unknownResp = client.get("/does-not-exist")
        assertEquals(HttpStatusCode.Unauthorized, unknownResp.status)

        // Unauthenticated WebSocket upgrade must fail (401 before upgrade).
        val wsClient = createClient { install(ClientWebSockets) }
        try {
            wsClient.webSocket("/events") {
                fail("Unauthenticated WebSocket should not upgrade")
            }
            fail("Expected WebSocket handshake to be rejected with 401")
        } catch (_: Exception) {
            // Expected rejection before WS upgrade.
        }
    }

    @Test
    fun focusQueryRequiresAuthorizationAndSelectsOnlyInputFocus() = testApplication {
        val backend = FakeBackend()
        val first = backend.tree.first()
        backend.tree = listOf(first.copy(focused = false), first.copy(id = "target", focused = true))
        application { configureBridgeModule(backend = backend, tokenProvider = { token }) }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/tree?focus=true").status)
        val response = client.get("/tree?focus=true") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        val nodes = BridgeJson.instance.parseToJsonElement(response.bodyAsText()).jsonArray
        assertEquals("target", nodes.single().jsonObject["id"]?.jsonPrimitive?.content)
        assertEquals(false, backend.lastAfterKey)
        val full = client.get("/tree?after_key=true") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(true, backend.lastAfterKey)
        assertEquals(2, BridgeJson.instance.parseToJsonElement(full.bodyAsText()).jsonArray.size)
    }

    @Test
    fun getTreeReturnsFlatArrayWithExactContractFields() = testApplication {
        val backend = FakeBackend()
        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        val response = client.get("/tree") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, response.status)

        val array: JsonArray = BridgeJson.instance.parseToJsonElement(response.bodyAsText()).jsonArray
        assertEquals(1, array.size)
        val obj: JsonObject = array[0].jsonObject
        assertEquals(
            setOf("id", "label", "role", "clickable", "focusable", "focused", "visible", "bounds"),
            obj.keys,
        )
        assertEquals("g1-n0", obj["id"]?.jsonPrimitive?.content)
        assertEquals("YouTube", obj["label"]?.jsonPrimitive?.content)
        assertEquals("button", obj["role"]?.jsonPrimitive?.content)
        assertEquals(true, obj["clickable"]?.jsonPrimitive?.boolean)
        assertEquals(true, obj["focusable"]?.jsonPrimitive?.boolean)
        assertEquals(false, obj["focused"]?.jsonPrimitive?.boolean)
        assertEquals(true, obj["visible"]?.jsonPrimitive?.boolean)
        assertEquals(listOf(10, 20, 310, 220), obj["bounds"]?.jsonArray?.map { it.jsonPrimitive.int })
    }

    @Test
    fun postActionHandlesFocusClickStaleAndInvalidPayloads() = testApplication {
        val backend = FakeBackend()
        val executed = mutableListOf<Pair<String, NodeAction>>()
        backend.actionHandler = { id, action, _ ->
            executed.add(id to action)
            id == "g1-n0"
        }

        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        val focusResp = client.post("/action") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"g1-n0","action":"focus"}""")
        }
        assertEquals(HttpStatusCode.OK, focusResp.status)
        assertTrue(BridgeJson.instance.decodeFromString<ActionResponseDto>(focusResp.bodyAsText()).ok)

        val clickResp = client.post("/action") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"g1-n0","action":"click"}""")
        }
        assertEquals(HttpStatusCode.OK, clickResp.status)
        assertTrue(BridgeJson.instance.decodeFromString<ActionResponseDto>(clickResp.bodyAsText()).ok)

        val staleResp = client.post("/action") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"g0-stale","action":"click"}""")
        }
        assertEquals(HttpStatusCode.OK, staleResp.status)
        assertFalse(BridgeJson.instance.decodeFromString<ActionResponseDto>(staleResp.bodyAsText()).ok)

        val badActionResp = client.post("/action") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"g1-n0","action":"swipe"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badActionResp.status)
        assertFalse(BridgeJson.instance.decodeFromString<ActionResponseDto>(badActionResp.bodyAsText()).ok)

        val malformedResp = client.post("/action") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""not-json""")
        }
        assertEquals(HttpStatusCode.BadRequest, malformedResp.status)

        assertEquals(
            listOf("g1-n0" to NodeAction.FOCUS, "g1-n0" to NodeAction.CLICK, "g0-stale" to NodeAction.CLICK),
            executed,
        )
    }

    @Test
    fun getScreenshotValidatesMaxWidthAndMapsOutcomes() = testApplication {
        val backend = FakeBackend()
        var receivedMaxWidth: Int? = -1
        backend.screenshotHandler = { maxWidth ->
            receivedMaxWidth = maxWidth
            ScreenshotOutcome.Success("YWJj", "image/jpeg")
        }

        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        val okResp = client.get("/screenshot?max_width=960") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, okResp.status)
        assertEquals(960, receivedMaxWidth)
        val dto = BridgeJson.instance.decodeFromString<ScreenshotResponseDto>(okResp.bodyAsText())
        assertEquals("YWJj", dto.data)
        assertEquals("image/jpeg", dto.mimeType)

        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/screenshot?max_width=0") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/screenshot?max_width=9999") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/screenshot?max_width=abc") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status,
        )

        backend.screenshotHandler = { ScreenshotOutcome.RateLimited("slow down") }
        assertEquals(
            HttpStatusCode.TooManyRequests,
            client.get("/screenshot") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status,
        )

        backend.screenshotHandler = { ScreenshotOutcome.Unavailable("drm") }
        assertEquals(
            HttpStatusCode.ServiceUnavailable,
            client.get("/screenshot") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status,
        )
    }

    @Test
    fun websocketEventsStreamsSupportedAccessibilityEventsWithBearerAuth() = testApplication {
        val backend = FakeBackend()
        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        val wsClient = createClient { install(ClientWebSockets) }
        val received = mutableListOf<AccessibilityBridgeEvent>()

        wsClient.webSocket(
            path = "/events",
            request = {
                header(HttpHeaders.Authorization, "Bearer $token")
            },
        ) {
            val emitter = async {
                withTimeout(5_000L) {
                    backend.eventHub.subscriberCount.first { it > 0 }
                }
                backend.eventHub.publish(EventHub.TYPE_WINDOW_STATE_CHANGED, packageName = "com.tv.launcher", windowId = 1)
                backend.eventHub.publish(EventHub.TYPE_WINDOW_CONTENT_CHANGED, packageName = "com.tv.launcher", windowId = 1)
                backend.eventHub.publish(EventHub.TYPE_VIEW_FOCUSED, packageName = "com.tv.launcher", windowId = 1, text = "Netflix")
            }

            withTimeout(5_000L) {
                repeat(3) {
                    val frame = incoming.receive() as? Frame.Text
                    assertNotNull(frame)
                    received.add(BridgeJson.instance.decodeFromString(frame!!.readText()))
                }
            }
            emitter.await()
        }

        assertEquals(
            listOf(
                EventHub.TYPE_WINDOW_STATE_CHANGED,
                EventHub.TYPE_WINDOW_CONTENT_CHANGED,
                EventHub.TYPE_VIEW_FOCUSED,
            ),
            received.map { it.type },
        )
        assertEquals("Netflix", received[2].text)
    }

    @Test
    fun computeScaledDimensionsDownscalesProportionallyWithoutUpscaling() {
        assertEquals(960 to 540, ScreenshotCapturer.computeScaledDimensions(1920, 1080, 960))
        assertEquals(1920 to 1080, ScreenshotCapturer.computeScaledDimensions(1920, 1080, 3840))
        assertEquals(1280 to 720, ScreenshotCapturer.computeScaledDimensions(3840, 2160, 1280))
    }

    @Test
    fun bridgeHttpServerRefusesWildcardPublicOrMissingTokenAtStart() {
        val backend = FakeBackend()

        val wildcardServer = BridgeHttpServer(
            host = "0.0.0.0",
            port = 8765,
            backend = backend,
            tokenProvider = { token },
        )
        try {
            wildcardServer.start()
            fail("Expected wildcard bind to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        val publicServer = BridgeHttpServer(
            host = "8.8.8.8",
            port = 8765,
            backend = backend,
            tokenProvider = { token },
        )
        try {
            publicServer.start()
            fail("Expected public IP bind to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        val noTokenServer = BridgeHttpServer(
            host = "127.0.0.1",
            port = 8765,
            backend = backend,
            tokenProvider = { null },
        )
        try {
            noTokenServer.start()
            fail("Expected missing token to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun postLaunchValidatesPackageAndRequiresAuth() = testApplication {
        val backend = FakeBackend()
        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        val unauth = client.post("/launch") {
            contentType(ContentType.Application.Json)
            setBody("""{"target":"com.stremio.one"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)

        val okResp = client.post("/launch") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""{"target":"com.stremio.one"}""")
        }
        assertEquals(HttpStatusCode.OK, okResp.status)
        assertTrue(BridgeJson.instance.decodeFromString<ActionResponseDto>(okResp.bodyAsText()).ok)

        val missingResp = client.post("/launch") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""{"target":"com.example.missing"}""")
        }
        assertEquals(HttpStatusCode.OK, missingResp.status)
        assertFalse(BridgeJson.instance.decodeFromString<ActionResponseDto>(missingResp.bodyAsText()).ok)

        val badTarget = client.post("/launch") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""{"target":"https://example.com"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badTarget.status)
    }

    @Test
    fun postActionSetProgressValidatesValue() = testApplication {
        val backend = FakeBackend()
        var capturedValue: Float? = null
        backend.actionHandler = { id, action, value ->
            if (id == "g1-n0" && action == NodeAction.SET_PROGRESS) {
                capturedValue = value
                true
            } else {
                false
            }
        }
        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        val missingVal = client.post("/action") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""{"id":"g1-n0","action":"set_progress"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, missingVal.status)

        val okResp = client.post("/action") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""{"id":"g1-n0","action":"set_progress","value":7450.0}""")
        }
        assertEquals(HttpStatusCode.OK, okResp.status)
        assertTrue(BridgeJson.instance.decodeFromString<ActionResponseDto>(okResp.bodyAsText()).ok)
        assertEquals(7450.0f, capturedValue)
    }

    @Test
    fun getPlaybackRequiresAuthAndReturnsPlaybackStateDto() = testApplication {
        val backend = FakeBackend()
        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        val unauth = client.get("/playback")
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)

        val okResp = client.get("/playback") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, okResp.status)
        val dto = BridgeJson.instance.decodeFromString<PlaybackStateDto>(okResp.bodyAsText())
        assertTrue(dto.available)
        assertEquals("playing", dto.state)
        assertTrue(dto.playing)
        assertEquals(45_000L, dto.positionMs)
        assertEquals(120_000L, dto.durationMs)
        assertEquals("Sample Video", dto.title)
        assertEquals("com.google.android.youtube.tv", dto.packageName)

        backend.playbackHandler = { PlaybackStateDto(available = false) }
        val unavailResp = client.get("/playback") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, unavailResp.status)
        val unavailDto = BridgeJson.instance.decodeFromString<PlaybackStateDto>(unavailResp.bodyAsText())
        assertFalse(unavailDto.available)
        assertEquals("idle", unavailDto.state)
        assertFalse(unavailDto.playing)
        assertEquals(0L, unavailDto.positionMs)
    }

    @Test
    fun postSeekRequiresAuthValidatesNonNegativeAndDelegates() = testApplication {
        val backend = FakeBackend()
        val seekTargets = mutableListOf<Long>()
        backend.seekHandler = { pos ->
            seekTargets.add(pos)
            pos <= 120_000L
        }
        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        val unauth = client.post("/seek") {
            contentType(ContentType.Application.Json)
            setBody("""{"positionMs":30000}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)

        val validResp = client.post("/seek") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""{"positionMs":30000}""")
        }
        assertEquals(HttpStatusCode.OK, validResp.status)
        assertTrue(BridgeJson.instance.decodeFromString<ActionResponseDto>(validResp.bodyAsText()).ok)

        val zeroResp = client.post("/seek") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""{"positionMs":0}""")
        }
        assertEquals(HttpStatusCode.OK, zeroResp.status)
        assertTrue(BridgeJson.instance.decodeFromString<ActionResponseDto>(zeroResp.bodyAsText()).ok)

        val noSessionResp = client.post("/seek") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""{"positionMs":999999}""")
        }
        assertEquals(HttpStatusCode.OK, noSessionResp.status)
        assertFalse(BridgeJson.instance.decodeFromString<ActionResponseDto>(noSessionResp.bodyAsText()).ok)

        val negativeResp = client.post("/seek") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""{"positionMs":-1}""")
        }
        assertEquals(HttpStatusCode.BadRequest, negativeResp.status)
        assertFalse(BridgeJson.instance.decodeFromString<ActionResponseDto>(negativeResp.bodyAsText()).ok)

        val malformedResp = client.post("/seek") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody("""not-json""")
        }
        assertEquals(HttpStatusCode.BadRequest, malformedResp.status)

        assertEquals(listOf(30_000L, 0L, 999_999L), seekTargets)
    }

    @Test
    fun postActionFocusAndClickReturnsFocusedFlag() = testApplication {
        val backend = FakeBackend()
        backend.actionDetailedHandler = { id, action, _ ->
            if (id == "g1-n0" && action == NodeAction.FOCUS_AND_CLICK) {
                ActionResponseDto(ok = false, focused = true)
            } else {
                ActionResponseDto(ok = false)
            }
        }
        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        val resp = client.post("/action") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"g1-n0","action":"focus_and_click"}""")
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val body = BridgeJson.instance.parseToJsonElement(resp.bodyAsText()).jsonObject
        assertEquals(false, body["ok"]?.jsonPrimitive?.boolean)
        assertEquals(true, body["focused"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun getAppsAndPostIntentEnforceAuthValidationAndReturnContracts() = testApplication {
        val backend = FakeBackend()
        application {
            configureBridgeModule(backend = backend, tokenProvider = { token })
        }

        assertEquals(HttpStatusCode.Unauthorized, client.get("/apps").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/intent") {
            contentType(ContentType.Application.Json)
            setBody("""{"uri":"nuvio://open"}""")
        }.status)

        val appsResp = client.get("/apps") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, appsResp.status)
        val apps = BridgeJson.instance.parseToJsonElement(appsResp.bodyAsText()).jsonArray
        assertEquals(1, apps.size)
        assertEquals("com.nuvio.tv", apps[0].jsonObject["packageName"]?.jsonPrimitive?.content)

        val allAppsResp = client.get("/apps?all=true") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(2, BridgeJson.instance.parseToJsonElement(allAppsResp.bodyAsText()).jsonArray.size)

        val blockedResp = client.post("/intent") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"uri":"file:///etc/passwd"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, blockedResp.status)

        val selfPkgResp = client.post("/intent") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"uri":"https://example.com","packageName":"dev.cathode.bridge"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, selfPkgResp.status)

        val okResp = client.post("/intent") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"uri":"stremio://search","dryRun":true}""")
        }
        assertEquals(HttpStatusCode.OK, okResp.status)
        val decoded = BridgeJson.instance.decodeFromString<IntentResponseDto>(okResp.bodyAsText())
        assertTrue(decoded.ok)
        assertEquals("com.nuvio.tv", decoded.resolvedPackage)
        assertEquals(listOf("com.nuvio.tv", "com.stremio.one"), decoded.candidates)
    }
}
