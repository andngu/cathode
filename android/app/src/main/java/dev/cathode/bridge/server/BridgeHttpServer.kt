package dev.cathode.bridge.server

import dev.cathode.bridge.accessibility.IntentLauncher
import dev.cathode.bridge.accessibility.OverlayRequestValidator
import dev.cathode.bridge.accessibility.ScreenshotCapturer
import dev.cathode.bridge.accessibility.ScreenshotOutcome
import dev.cathode.bridge.accessibility.ValidatedOverlayState
import dev.cathode.bridge.config.BindAddressResult
import dev.cathode.bridge.config.BindAddressValidator
import dev.cathode.bridge.config.TokenGenerator
import dev.cathode.bridge.launcher.FeedValidation
import dev.cathode.bridge.launcher.LauncherBackendRegistry
import dev.cathode.bridge.launcher.LauncherCard
import dev.cathode.bridge.launcher.LauncherFeedPutResponse
import dev.cathode.bridge.launcher.LauncherFeedServer
import dev.cathode.bridge.launcher.LauncherFeedStore
import dev.cathode.bridge.launcher.LauncherFeedValidator
import dev.cathode.bridge.mirror.MirrorStartValidator
import dev.cathode.bridge.mirror.MirrorTvStartValidator
import dev.cathode.bridge.mirror.ValidatedMirrorStart
import dev.cathode.bridge.mirror.ValidatedMirrorTvStart
import dev.cathode.bridge.model.AccessibilityBridgeEvent
import dev.cathode.bridge.model.ActionRequestDto
import dev.cathode.bridge.model.ActionResponseDto
import dev.cathode.bridge.model.AppInfoDto
import dev.cathode.bridge.model.ErrorResponseDto
import dev.cathode.bridge.model.IntentRequestDto
import dev.cathode.bridge.model.IntentResponseDto
import dev.cathode.bridge.model.LaunchRequestDto
import dev.cathode.bridge.model.MirrorStartRequestDto
import dev.cathode.bridge.model.MirrorStartResponseDto
import dev.cathode.bridge.model.MirrorTvStartRequestDto
import dev.cathode.bridge.model.NodeAction
import dev.cathode.bridge.model.OverlayRequestDto
import dev.cathode.bridge.model.PlaybackStateDto
import dev.cathode.bridge.model.ScreenshotResponseDto
import dev.cathode.bridge.model.SeekRequestDto
import dev.cathode.bridge.model.TapRequestDto
import dev.cathode.bridge.model.TapResponseDto
import dev.cathode.bridge.model.TreeNodeDto
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.utils.io.core.readBytes
import io.ktor.utils.io.readRemaining
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

interface BridgeBackend {
    suspend fun getTree(focusOnly: Boolean, afterKey: Boolean): List<TreeNodeDto>
    suspend fun performAction(id: String, action: NodeAction, value: Float? = null): Boolean
    suspend fun performActionDetailed(id: String, action: NodeAction, value: Float? = null): ActionResponseDto =
        ActionResponseDto(ok = performAction(id, action, value))
    suspend fun launchApp(target: String): Boolean
    suspend fun getApps(includeAll: Boolean): List<AppInfoDto> = emptyList()
    suspend fun launchIntent(request: IntentRequestDto): IntentResponseDto =
        IntentResponseDto(ok = false, error = "action_unsupported")
    suspend fun captureScreenshot(maxWidth: Int?): ScreenshotOutcome
    suspend fun getPlayback(): PlaybackStateDto
    suspend fun seekTo(positionMs: Long): Boolean
    suspend fun updateOverlay(state: ValidatedOverlayState): Boolean = false
    suspend fun startMirror(config: ValidatedMirrorStart): MirrorStartResponseDto =
        MirrorStartResponseDto(ok = false, error = "unsupported")
    suspend fun stopMirror(): Boolean = false
    suspend fun startTvMirror(config: ValidatedMirrorTvStart): MirrorStartResponseDto =
        MirrorStartResponseDto(ok = false, error = "unsupported")
    suspend fun stopTvMirror(): Boolean = false
    suspend fun performTap(xNorm: Float, yNorm: Float): TapResponseDto =
        TapResponseDto(ok = false, error = "unsupported")
    val events: SharedFlow<AccessibilityBridgeEvent>

    /**
     * Publishes a `launcher.resume` event (text = macro name) on the event bus, e.g.
     * `EventHub.publish(type = "launcher.resume", text = macro)`. Returns false when unsupported.
     */
    fun publishLauncherResume(card: LauncherCard): Boolean = false
}

object BridgeJson {
    val instance: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
        explicitNulls = false
    }
}

fun Application.configureBridgeModule(
    backend: BridgeBackend,
    tokenProvider: () -> String?,
    maxWsClients: Int = BridgeHttpServer.MAX_WS_CLIENTS,
    onWsClientCountChanged: (Int) -> Unit = {},
    bridgePackageName: String = BridgeHttpServer.DEFAULT_BRIDGE_PACKAGE,
    feedStore: LauncherFeedStore? = LauncherFeedStore.instance,
) {
    val activeWsClients = AtomicInteger(0)

    install(ContentNegotiation) {
        json(BridgeJson.instance, contentType = ContentType.Application.Json)
    }

    install(StatusPages) {
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponseDto("internal server error"),
            )
        }
    }

    install(WebSockets) {
        pingPeriod = Duration.ofSeconds(15)
        timeout = Duration.ofSeconds(30)
        maxFrameSize = 64 * 1024L
        masking = false
    }

    // Protect ALL routes (HTTP + WebSocket upgrade) before routing runs.
    installBearerAuth(tokenProvider)

    routing {
        get("/tree") {
            val tree = backend.getTree(
                focusOnly = call.request.queryParameters["focus"] == "true",
                afterKey = call.request.queryParameters["after_key"] == "true",
            )
            call.respond(HttpStatusCode.OK, tree)
        }

        post("/action") {
            val rawBody = try {
                call.receiveText()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            if (rawBody.length > BridgeHttpServer.MAX_ACTION_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ActionResponseDto(ok = false))
                return@post
            }

            val request = try {
                BridgeJson.instance.decodeFromString<ActionRequestDto>(rawBody)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            val nodeId = request.id.trim()
            val action = NodeAction.fromWire(request.action)
            if (nodeId.isEmpty() || action == null) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }
            if (action == NodeAction.SET_PROGRESS && (request.value == null || !request.value.isFinite())) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            val outcome = backend.performActionDetailed(nodeId, action, request.value)
            call.respond(HttpStatusCode.OK, outcome)
        }

        post("/launch") {
            val rawBody = try {
                call.receiveText()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            if (rawBody.length > BridgeHttpServer.MAX_ACTION_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ActionResponseDto(ok = false))
                return@post
            }

            val request = try {
                BridgeJson.instance.decodeFromString<LaunchRequestDto>(rawBody)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            val target = request.target.trim()
            if (target.length > 256 || !BridgeHttpServer.PACKAGE_NAME_REGEX.matches(target)) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            val ok = backend.launchApp(target)
            call.respond(HttpStatusCode.OK, ActionResponseDto(ok = ok))
        }

        put("/launcher/feed") {
            val store = feedStore
            if (store == null) {
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponseDto("launcher feed unavailable"))
                return@put
            }
            val ct = call.request.contentType()
            if (!ct.match(ContentType.Application.Json)) {
                call.respond(HttpStatusCode.UnsupportedMediaType, ErrorResponseDto("expected application/json"))
                return@put
            }
            val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
            if (declared != null && declared > LauncherFeedValidator.MAX_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponseDto("payload too large"))
                return@put
            }
            val bytes = try {
                call.receiveChannel().readRemaining(LauncherFeedValidator.MAX_BODY_BYTES.toLong() + 1).readBytes()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponseDto("invalid_request"))
                return@put
            }
            if (bytes.size > LauncherFeedValidator.MAX_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponseDto("payload too large"))
                return@put
            }
            when (val result = LauncherFeedValidator.validate(bytes.toString(Charsets.UTF_8), bridgePackageName)) {
                is FeedValidation.Invalid ->
                    call.respond(HttpStatusCode.BadRequest, ErrorResponseDto(result.error))
                is FeedValidation.Ok -> {
                    try {
                        store.save(result.value)
                    } catch (_: java.io.IOException) {
                        call.respond(HttpStatusCode.InternalServerError, ErrorResponseDto("storage_error"))
                        return@put
                    }
                    val f = result.value.feed
                    call.respond(
                        HttpStatusCode.OK,
                        LauncherFeedPutResponse(
                            ok = true,
                            continueWatching = f.continueWatching.size,
                            upcomingCalendar = f.upcomingCalendar.size,
                            artwork = result.value.artwork.size,
                            droppedFields = result.value.droppedFields,
                        ),
                    )
                }
            }
        }

        get("/apps") {
            val includeAll = call.request.queryParameters["all"] == "true"
            call.respond(HttpStatusCode.OK, backend.getApps(includeAll))
        }

        post("/intent") {
            val rawBody = try {
                call.receiveText()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, IntentResponseDto(ok = false, error = "invalid_request"))
                return@post
            }

            if (rawBody.length > BridgeHttpServer.MAX_ACTION_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, IntentResponseDto(ok = false, error = "payload_too_large"))
                return@post
            }

            val request = try {
                BridgeJson.instance.decodeFromString<IntentRequestDto>(rawBody)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, IntentResponseDto(ok = false, error = "invalid_request"))
                return@post
            }

            val validation = IntentLauncher.validateRequest(request, bridgePackageName)
            if (validation is IntentLauncher.ValidationResult.Invalid) {
                call.respond(HttpStatusCode.BadRequest, IntentResponseDto(ok = false, error = validation.error))
                return@post
            }

            val outcome = backend.launchIntent(request)
            call.respond(HttpStatusCode.OK, outcome)
        }

        get("/playback") {
            val state = backend.getPlayback()
            call.respond(HttpStatusCode.OK, state)
        }

        post("/seek") {
            val rawBody = try {
                call.receiveText()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            if (rawBody.length > BridgeHttpServer.MAX_ACTION_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ActionResponseDto(ok = false))
                return@post
            }

            val request = try {
                BridgeJson.instance.decodeFromString<SeekRequestDto>(rawBody)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            if (request.positionMs < 0L) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            val ok = backend.seekTo(request.positionMs)
            call.respond(HttpStatusCode.OK, ActionResponseDto(ok = ok))
        }

        post("/overlay") {
            val rawBody = try {
                call.receiveText()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            if (rawBody.length > BridgeHttpServer.MAX_ACTION_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ActionResponseDto(ok = false))
                return@post
            }

            val request = try {
                BridgeJson.instance.decodeFromString<OverlayRequestDto>(rawBody)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            val validated = OverlayRequestValidator.validate(request)
            if (validated == null) {
                call.respond(HttpStatusCode.BadRequest, ActionResponseDto(ok = false))
                return@post
            }

            val ok = backend.updateOverlay(validated)
            call.respond(HttpStatusCode.OK, ActionResponseDto(ok = ok))
        }

        post("/mirror/start") {
            val rawBody = try {
                call.receiveText()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, MirrorStartResponseDto(ok = false, error = "invalid_request"))
                return@post
            }

            if (rawBody.length > BridgeHttpServer.MAX_ACTION_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, MirrorStartResponseDto(ok = false, error = "payload_too_large"))
                return@post
            }

            val request = try {
                BridgeJson.instance.decodeFromString<MirrorStartRequestDto>(rawBody)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, MirrorStartResponseDto(ok = false, error = "invalid_json"))
                return@post
            }

            val validated = MirrorStartValidator.validate(request)
            if (validated == null) {
                call.respond(HttpStatusCode.BadRequest, MirrorStartResponseDto(ok = false, error = "invalid_config"))
                return@post
            }

            val response = backend.startMirror(validated)
            val status = if (response.ok) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            call.respond(status, response)
        }

        post("/mirror/stop") {
            val ok = backend.stopMirror()
            call.respond(HttpStatusCode.OK, ActionResponseDto(ok = ok))
        }

        post("/mirror/tv/start") {
            val rawBody = try {
                call.receiveText()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, MirrorStartResponseDto(ok = false, error = "invalid_request"))
                return@post
            }

            if (rawBody.length > BridgeHttpServer.MAX_ACTION_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, MirrorStartResponseDto(ok = false, error = "payload_too_large"))
                return@post
            }

            val request = try {
                BridgeJson.instance.decodeFromString<MirrorTvStartRequestDto>(rawBody)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, MirrorStartResponseDto(ok = false, error = "invalid_json"))
                return@post
            }

            val validated = MirrorTvStartValidator.validate(request)
            if (validated == null) {
                call.respond(HttpStatusCode.BadRequest, MirrorStartResponseDto(ok = false, error = "invalid_config"))
                return@post
            }

            val response = backend.startTvMirror(validated)
            val status = if (response.ok) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            call.respond(status, response)
        }

        post("/mirror/tv/stop") {
            val ok = backend.stopTvMirror()
            call.respond(HttpStatusCode.OK, ActionResponseDto(ok = ok))
        }

        post("/tap") {
            val rawBody = try {
                call.receiveText()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, TapResponseDto(ok = false, error = "invalid_request"))
                return@post
            }

            if (rawBody.length > BridgeHttpServer.MAX_ACTION_BODY_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, TapResponseDto(ok = false, error = "payload_too_large"))
                return@post
            }

            val request = try {
                BridgeJson.instance.decodeFromString<TapRequestDto>(rawBody)
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, TapResponseDto(ok = false, error = "invalid_coordinates"))
                return@post
            }

            if (!request.x.isFinite() || !request.y.isFinite() ||
                request.x < 0f || request.x > 1f || request.y < 0f || request.y > 1f
            ) {
                call.respond(HttpStatusCode.BadRequest, TapResponseDto(ok = false, error = "invalid_coordinates"))
                return@post
            }

            val response = backend.performTap(request.x, request.y)
            call.respond(HttpStatusCode.OK, response)
        }

        get("/screenshot") {
            val rawMaxWidth = call.request.queryParameters["max_width"]
            val maxWidth = if (rawMaxWidth != null) {
                val parsed = rawMaxWidth.toIntOrNull()
                if (parsed == null || parsed <= 0 || parsed > ScreenshotCapturer.MAX_ALLOWED_WIDTH) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponseDto(
                            "max_width must be an integer between 1 and ${ScreenshotCapturer.MAX_ALLOWED_WIDTH}",
                        ),
                    )
                    return@get
                }
                parsed
            } else {
                null
            }

            when (val outcome = backend.captureScreenshot(maxWidth)) {
                is ScreenshotOutcome.Success -> {
                    call.respond(
                        HttpStatusCode.OK,
                        ScreenshotResponseDto(
                            data = outcome.dataBase64,
                            mimeType = outcome.mimeType,
                        ),
                    )
                }
                is ScreenshotOutcome.RateLimited -> {
                    call.respond(
                        HttpStatusCode.TooManyRequests,
                        ErrorResponseDto(outcome.message),
                    )
                }
                is ScreenshotOutcome.Unavailable -> {
                    call.respond(
                        HttpStatusCode.ServiceUnavailable,
                        ErrorResponseDto(outcome.message),
                    )
                }
            }
        }

        webSocket("/events") {
            val currentCount = activeWsClients.incrementAndGet()
            if (currentCount > maxWsClients) {
                activeWsClients.decrementAndGet()
                close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too many event clients"))
                return@webSocket
            }
            onWsClientCountChanged(currentCount)

            // Per-client bounded channel so slow clients drop oldest events instead of stalling the bus.
            val outbound = Channel<String>(
                capacity = BridgeHttpServer.WS_PER_CLIENT_BUFFER,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )

            try {
                coroutineScope {
                    val eventCollector = launch {
                        backend.events.collect { event ->
                            outbound.trySend(BridgeJson.instance.encodeToString(event))
                        }
                    }

                    val frameSender = launch {
                        for (payload in outbound) {
                            send(Frame.Text(payload))
                        }
                    }

                    try {
                        // Drain incoming frames until client closes or times out.
                        for (frame in incoming) {
                            if (frame is Frame.Close) break
                        }
                    } finally {
                        eventCollector.cancel()
                        outbound.close()
                        frameSender.cancel()
                    }
                }
            } finally {
                outbound.close()
                val remaining = activeWsClients.decrementAndGet().coerceAtLeast(0)
                onWsClientCountChanged(remaining)
            }
        }
    }
}

class BridgeHttpServer(
    private val host: String,
    private val port: Int,
    private val backend: BridgeBackend,
    private val tokenProvider: () -> String?,
    private val onWsClientCountChanged: (Int) -> Unit = {},
    private val bridgePackageName: String = DEFAULT_BRIDGE_PACKAGE,
    private val feedStore: LauncherFeedStore? = LauncherFeedStore.instance,
    private val feedPort: Int = LauncherFeedServer.DEFAULT_PORT,
) {
    @Volatile
    private var engine: ApplicationEngine? = null

    @Volatile
    private var feedServer: LauncherFeedServer? = null

    @Synchronized
    fun start() {
        if (engine != null) return

        val hostValidation = BindAddressValidator.validateHost(host)
        require(hostValidation is BindAddressResult.Valid) {
            (hostValidation as BindAddressResult.Invalid).reason
        }
        require(BindAddressValidator.isValidPort(port)) {
            "Invalid port: $port"
        }
        val token = tokenProvider()
        require(token != null && TokenGenerator.validate(token) == null) {
            "Valid Bearer token must be configured before starting server"
        }

        val server = embeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>(
            factory = CIO,
            port = port,
            host = hostValidation.normalizedHost,
            configure = {
                connectionGroupSize = 2
                workerGroupSize = 2
                callGroupSize = 4
                connectionIdleTimeoutSeconds = 45
            },
        ) {
            configureBridgeModule(
                backend = backend,
                tokenProvider = tokenProvider,
                onWsClientCountChanged = onWsClientCountChanged,
                bridgePackageName = bridgePackageName,
                feedStore = feedStore,
            )
        }
        server.start(wait = false)
        engine = server
        LauncherBackendRegistry.backend = backend
        if (feedStore != null && feedPort != port) {
            feedServer = LauncherFeedServer(feedStore, feedPort).also { it.start() }
        }
    }

    @Synchronized
    fun stop() {
        val current = engine ?: return
        engine = null
        if (LauncherBackendRegistry.backend === backend) LauncherBackendRegistry.backend = null
        feedServer?.stop()
        feedServer = null
        try {
            current.stop(gracePeriodMillis = 500L, timeoutMillis = 1_500L)
        } catch (_: Exception) {
            // Best-effort shutdown.
        } finally {
            onWsClientCountChanged(0)
        }
    }

    fun isRunning(): Boolean = engine != null

    companion object {
        const val DEFAULT_BRIDGE_PACKAGE = "dev.cathode.bridge"
        const val MAX_WS_CLIENTS = 8
        const val WS_PER_CLIENT_BUFFER = 32
        const val MAX_ACTION_BODY_BYTES = 4 * 1024
        val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
