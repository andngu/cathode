package dev.cathode.bridge.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenGeneratorTest {

    @Test
    fun generatesHighEntropyValidUniqueTokens() {
        val first = TokenGenerator.generate()
        val second = TokenGenerator.generate()

        assertEquals(43, first.length)
        assertNull(TokenGenerator.validate(first))
        assertNull(TokenGenerator.validate(second))
        assertNotEquals(first, second)
    }

    @Test
    fun rejectsWeakOrMalformedTokens() {
        assertNotNull(TokenGenerator.validate(null))
        assertNotNull(TokenGenerator.validate(""))
        assertNotNull(TokenGenerator.validate("too-short-token"))
        assertNotNull(TokenGenerator.validate("a".repeat(31)))
        assertNull(TokenGenerator.validate("a".repeat(32)))
        assertNotNull(TokenGenerator.validate("a".repeat(257)))
        assertNotNull(TokenGenerator.validate("validprefix_" + "a".repeat(20) + " space"))
        assertNotNull(TokenGenerator.validate("validprefix_" + "a".repeat(20) + "\nnewline"))
    }

    @Test
    fun fingerprintAndMaskDoNotExposeSecret() {
        val token = TokenGenerator.generate()
        val fp = TokenGenerator.fingerprint(token)
        val masked = TokenGenerator.masked(token)

        assertTrue(fp.startsWith("sha256:"))
        assertEquals(15, fp.length)
        assertFalse(fp.contains(token))
        assertFalse(masked.contains(token.substring(0, 12)))
        assertTrue(masked.endsWith(token.takeLast(4)))
    }
}
