package dev.cathode.bridge.server

import dev.cathode.bridge.config.TokenGenerator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BearerAuthTest {

    private val validToken = TokenGenerator.generate()

    @Test
    fun acceptsValidBearerTokenCaseInsensitiveScheme() {
        assertTrue(BearerAuth.isAuthorized("Bearer $validToken", validToken))
        assertTrue(BearerAuth.isAuthorized("bearer $validToken", validToken))
        assertTrue(BearerAuth.isAuthorized("BEARER $validToken", validToken))
    }

    @Test
    fun rejectsMissingWrongOrMalformedAuthorizationHeaders() {
        assertFalse(BearerAuth.isAuthorized(null, validToken))
        assertFalse(BearerAuth.isAuthorized("", validToken))
        assertFalse(BearerAuth.isAuthorized("Bearer ", validToken))
        assertFalse(BearerAuth.isAuthorized("Basic $validToken", validToken))
        assertFalse(BearerAuth.isAuthorized("Bearer ${validToken}x", validToken))
        assertFalse(BearerAuth.isAuthorized("Bearer $validToken ", validToken))
        assertFalse(BearerAuth.isAuthorized("Bearer  $validToken", validToken))
        assertFalse(BearerAuth.isAuthorized(validToken, validToken))
    }

    @Test
    fun failsClosedWhenExpectedTokenIsMissingOrWeak() {
        assertFalse(BearerAuth.isAuthorized("Bearer $validToken", null))
        assertFalse(BearerAuth.isAuthorized("Bearer short", "short"))
    }

    @Test
    fun cachesExpectedDigestAndUpdatesImmediatelyOnRotation() {
        val nextToken = TokenGenerator.generate()
        assertTrue(BearerAuth.isAuthorized("Bearer $validToken", validToken))
        assertFalse(BearerAuth.isAuthorized("Bearer $nextToken", validToken))
        assertFalse(BearerAuth.isAuthorized("Bearer $validToken", nextToken))
        assertTrue(BearerAuth.isAuthorized("Bearer $nextToken", nextToken))
    }
}
