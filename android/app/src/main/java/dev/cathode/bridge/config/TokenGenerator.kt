package dev.cathode.bridge.config

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

object TokenGenerator {
    const val MIN_TOKEN_LENGTH = 32
    const val MAX_TOKEN_LENGTH = 256
    private const val RANDOM_BYTES = 32

    private val secureRandom = SecureRandom()

    fun generate(): String {
        val bytes = ByteArray(RANDOM_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun validate(token: String?): String? {
        if (token == null) return "Bearer token is required"
        if (token.length < MIN_TOKEN_LENGTH) {
            return "Bearer token must be at least $MIN_TOKEN_LENGTH characters"
        }
        if (token.length > MAX_TOKEN_LENGTH) {
            return "Bearer token must be at most $MAX_TOKEN_LENGTH characters"
        }
        for (ch in token) {
            if (ch.code !in 33..126) {
                return "Bearer token must contain only printable non-whitespace ASCII characters"
            }
        }
        return null
    }

    /**
     * Non-secret fingerprint safe for logs and diagnostics.
     */
    fun fingerprint(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return buildString(15) {
            append("sha256:")
            for (i in 0 until 4) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_CHARS[b ushr 4])
                append(HEX_CHARS[b and 0x0F])
            }
        }
    }

    fun masked(token: String?): String {
        if (token.isNullOrEmpty()) return "(not configured)"
        return if (token.length <= 6) "******" else "••••••••••••${token.takeLast(4)}"
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )
}
