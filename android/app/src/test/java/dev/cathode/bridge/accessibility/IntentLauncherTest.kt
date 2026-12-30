package dev.cathode.bridge.accessibility

import dev.cathode.bridge.model.IntentRequestDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentLauncherTest {

    private val bridgePkg = "dev.cathode.bridge"

    @Test
    fun acceptsAllowedDeepLinkSchemesAndActions() {
        val uris = listOf(
            "nuvio://open",
            "stremio://search",
            "https://tv.apple.com/show/severance",
            "http://192.168.1.10:8080/video",
            "market://details?id=com.spotify.tv.android",
            "spotify:search:jazz",
            "plex://",
        )
        for (uri in uris) {
            val result = IntentLauncher.validateRequest(IntentRequestDto(uri = uri), bridgePkg)
            assertTrue("Expected valid for $uri, got $result", result is IntentLauncher.ValidationResult.Valid)
        }

        val search = IntentLauncher.validateRequest(
            IntentRequestDto(
                action = "search",
                packageName = "com.nuvio.tv",
                extras = mapOf("query" to "Severance"),
            ),
            bridgePkg,
        )
        assertTrue(search is IntentLauncher.ValidationResult.Valid)
        assertEquals("SEARCH", (search as IntentLauncher.ValidationResult.Valid).normalizedAction)

        val mediaSearch = IntentLauncher.validateRequest(
            IntentRequestDto(action = "MEDIA_SEARCH", extras = mapOf("query" to "jazz")),
            bridgePkg,
        )
        assertTrue(mediaSearch is IntentLauncher.ValidationResult.Valid)
    }

    @Test
    fun rejectsDangerousSchemesSelfPackageAndBadExtras() {
        val blocked = listOf(
            "file:///etc/passwd",
            "content://settings/secure",
            "intent://scan/#Intent;end",
            "android-app://dev.cathode.bridge",
            "package:com.nuvio.tv",
            "javascript:alert(1)",
            "data:text/html,hi",
            "tel:5551234",
            "sms:5551234",
            "mailto:a@b.com",
            "blob:https://example.com/1",
            "about:blank",
        )
        for (uri in blocked) {
            val result = IntentLauncher.validateRequest(IntentRequestDto(uri = uri), bridgePkg)
            assertEquals(
                "Expected forbidden_scheme for $uri",
                IntentLauncher.ValidationResult.Invalid("forbidden_scheme"),
                result,
            )
        }

        assertEquals(
            IntentLauncher.ValidationResult.Invalid("forbidden_package"),
            IntentLauncher.validateRequest(IntentRequestDto(uri = "https://example.com", packageName = bridgePkg), bridgePkg),
        )
        assertEquals(
            IntentLauncher.ValidationResult.Invalid("invalid_action"),
            IntentLauncher.validateRequest(IntentRequestDto(uri = "https://example.com", action = "DELETE"), bridgePkg),
        )
        assertEquals(
            IntentLauncher.ValidationResult.Invalid("missing_uri"),
            IntentLauncher.validateRequest(IntentRequestDto(action = "VIEW"), bridgePkg),
        )
        assertEquals(
            IntentLauncher.ValidationResult.Invalid("invalid_uri"),
            IntentLauncher.validateRequest(IntentRequestDto(uri = "nuvio://open with spaces"), bridgePkg),
        )
        val tooManyExtras = (1..9).associate { "k$it" to "v$it" }
        assertEquals(
            IntentLauncher.ValidationResult.Invalid("invalid_extras"),
            IntentLauncher.validateRequest(IntentRequestDto(action = "SEARCH", extras = tooManyExtras), bridgePkg),
        )
    }
}
