package dev.cathode.bridge.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BindAddressValidatorTest {

    @Test
    fun acceptsLoopbackPrivateLanAndTailscaleAddresses() {
        val cases = listOf(
            "127.0.0.1" to AddressCategory.LOOPBACK,
            "::1" to AddressCategory.LOOPBACK,
            "10.0.0.15" to AddressCategory.PRIVATE_LAN,
            "172.16.0.1" to AddressCategory.PRIVATE_LAN,
            "172.31.255.254" to AddressCategory.PRIVATE_LAN,
            "192.168.1.42" to AddressCategory.PRIVATE_LAN,
            "100.64.0.1" to AddressCategory.TAILSCALE,
            "100.100.100.100" to AddressCategory.TAILSCALE,
            "100.127.255.254" to AddressCategory.TAILSCALE,
            "fd7a:115c:a1e0::42" to AddressCategory.TAILSCALE,
            "[fd7a:115c:a1e0::42]" to AddressCategory.TAILSCALE,
            "fd12:3456:789a::1" to AddressCategory.PRIVATE_LAN,
        )

        for ((host, expectedCategory) in cases) {
            val result = BindAddressValidator.validateHost(host)
            assertTrue("Expected valid for $host, got $result", result is BindAddressResult.Valid)
            assertEquals(expectedCategory, (result as BindAddressResult.Valid).category)
        }
    }

    @Test
    fun rejectsWildcardsPublicIpsHostnamesAndMalformedLiterals() {
        val forbidden = listOf(
            null,
            "",
            "   ",
            "*",
            "0.0.0.0",
            "0.1.2.3",
            "::",
            "::0",
            "localhost",
            "onn-tv.local",
            "8.8.8.8",
            "1.1.1.1",
            "100.63.255.255",
            "100.128.0.0",
            "172.15.255.255",
            "172.32.0.1",
            "169.254.1.1",
            "224.0.0.1",
            "255.255.255.255",
            "192.168.001.1",
            "192.168.1.256",
            "2001:4860:4860::8888",
            "fe80::1",
            "fe80::1%wlan0",
            "::ffff:192.168.1.1",
            "ff02::1",
        )

        for (host in forbidden) {
            val result = BindAddressValidator.validateHost(host)
            assertTrue("Expected invalid for '$host', got $result", result is BindAddressResult.Invalid)
        }
    }

    @Test
    fun validatesPortBounds() {
        assertFalse(BindAddressValidator.isValidPort(0))
        assertFalse(BindAddressValidator.isValidPort(80))
        assertFalse(BindAddressValidator.isValidPort(1023))
        assertTrue(BindAddressValidator.isValidPort(1024))
        assertTrue(BindAddressValidator.isValidPort(8765))
        assertTrue(BindAddressValidator.isValidPort(65535))
        assertFalse(BindAddressValidator.isValidPort(65536))
    }
}
