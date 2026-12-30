package dev.cathode.bridge.server

import dev.cathode.bridge.config.TokenGenerator
import dev.cathode.bridge.model.ErrorResponseDto
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.response.header
import io.ktor.server.response.respond
import java.security.MessageDigest

object BearerAuth {

    private const val BEARER_PREFIX = "bearer "

    private class CachedExpected(val token: String, val digest: ByteArray)

    @Volatile
    private var cachedExpected: CachedExpected? = null

    private val sha256Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

    /**
     * Extracts the token from an HTTP Authorization header using the Bearer scheme.
     * Returns null for missing headers, other schemes, or tokens with surrounding whitespace.
     */
    fun extractBearerToken(authorizationHeader: String?): String? {
        if (authorizationHeader == null) return null
        if (authorizationHeader.length <= BEARER_PREFIX.length) return null
        if (!authorizationHeader.regionMatches(0, BEARER_PREFIX, 0, BEARER_PREFIX.length, ignoreCase = true)) {
            return null
        }
        val token = authorizationHeader.substring(BEARER_PREFIX.length)
        if (token.isEmpty()) return null
        if (token.any { it.isWhitespace() }) return null
        return token
    }

    /**
     * Constant-time verification comparing SHA-256 digests via [MessageDigest.isEqual]
     * so neither token content nor token length leaks through timing.
     * Fails closed whenever the expected token is missing or invalid.
     */
    fun isAuthorized(authorizationHeader: String?, expectedToken: String?): Boolean {
        if (expectedToken == null) return false
        val cached = cachedExpected
        val expectedDigest = if (cached != null && cached.token == expectedToken) {
            cached.digest
        } else {
            if (TokenGenerator.validate(expectedToken) != null) return false
            val computed = sha256(expectedToken)
            cachedExpected = CachedExpected(expectedToken, computed)
            computed
        }
        val provided = extractBearerToken(authorizationHeader) ?: return false
        val providedDigest = sha256(provided)
        return MessageDigest.isEqual(expectedDigest, providedDigest)
    }

    private fun sha256(value: String): ByteArray {
        val md = sha256Local.get() ?: MessageDigest.getInstance("SHA-256")
        md.reset()
        return md.digest(value.toByteArray(Charsets.UTF_8))
    }
}

/**
 * Enforces Bearer authentication for EVERY route (HTTP and WebSocket upgrade) before routing runs.
 */
fun Application.installBearerAuth(tokenProvider: () -> String?) {
    intercept(ApplicationCallPipeline.Plugins) {
        val authHeader = call.request.headers[HttpHeaders.Authorization]
        val expected = tokenProvider()
        if (!BearerAuth.isAuthorized(authHeader, expected)) {
            call.response.header(HttpHeaders.WWWAuthenticate, "Bearer realm=\"cathode-bridge\"")
            call.respond(HttpStatusCode.Unauthorized, ErrorResponseDto("unauthorized"))
            finish()
            return@intercept
        }
    }
}
