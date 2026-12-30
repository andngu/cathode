package dev.cathode.bridge.launcher

import android.util.Log
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing

/**
 * Read-only loopback listener (127.0.0.1 only) that lets dev.cathode.launcher read the feed with
 * no calls outside the device. Deliberately separate from the authenticated Bridge listener: it serves
 * only GET /launcher/feed and GET /launcher/art/{id}, never uri/macro, and has no write routes.
 */
class LauncherFeedServer(
    private val store: LauncherFeedStore,
    private val port: Int = DEFAULT_PORT,
) {
    @Volatile
    private var engine: ApplicationEngine? = null

    @Synchronized
    fun start() {
        if (engine != null) return
        try {
            val server = embeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>(
                factory = CIO,
                port = port,
                host = LOOPBACK,
                configure = {
                    connectionGroupSize = 1
                    workerGroupSize = 1
                    callGroupSize = 2
                    connectionIdleTimeoutSeconds = 15
                },
            ) { configureLauncherFeedModule(store, port) }
            server.start(wait = false)
            engine = server
        } catch (e: Exception) {
            Log.w(TAG, "Launcher feed listener unavailable on $LOOPBACK:$port: ${e.message}")
        }
    }

    @Synchronized
    fun stop() {
        val current = engine ?: return
        engine = null
        try {
            current.stop(gracePeriodMillis = 200L, timeoutMillis = 800L)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "CathodeLauncherFeed"
        const val LOOPBACK = "127.0.0.1"
        const val DEFAULT_PORT = 8766
    }
}

fun Application.configureLauncherFeedModule(store: LauncherFeedStore, port: Int = LauncherFeedServer.DEFAULT_PORT) {
    val allowedHosts = setOf("127.0.0.1:$port", "localhost:$port", "127.0.0.1", "localhost")
    routing {
        get("/launcher/feed") {
            if (call.request.header(HttpHeaders.Host)?.lowercase() !in allowedHosts) {
                call.respond(HttpStatusCode.Forbidden)
                return@get
            }
            val snapshot = store.currentSnapshot()
            val etag = snapshot.etag
            call.response.header(HttpHeaders.ETag, etag)
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.response.header("X-Content-Type-Options", "nosniff")
            if (call.request.header(HttpHeaders.IfNoneMatch) == etag) {
                call.respond(HttpStatusCode.NotModified)
                return@get
            }
            call.respondText(snapshot.publicJson, ContentType.Application.Json)
        }
        get("/launcher/art/{id}") {
            if (call.request.header(HttpHeaders.Host)?.lowercase() !in allowedHosts) {
                call.respond(HttpStatusCode.Forbidden)
                return@get
            }
            val id = call.parameters["id"].orEmpty()
            val file = store.artFile(id)
            if (file == null) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            val bytes = try { file.readBytes() } catch (_: Exception) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            call.response.header(HttpHeaders.CacheControl, "private, max-age=3600")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondBytes(bytes, ContentType.Image.JPEG)
        }
    }
}
