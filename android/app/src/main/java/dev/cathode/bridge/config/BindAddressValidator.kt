package dev.cathode.bridge.config

import java.net.Inet6Address
import java.net.InetAddress

enum class AddressCategory(val displayName: String) {
    TAILSCALE("Tailscale"),
    PRIVATE_LAN("Private LAN"),
    LOOPBACK("Loopback"),
}

sealed interface BindAddressResult {
    data class Valid(
        val normalizedHost: String,
        val category: AddressCategory,
    ) : BindAddressResult

    data class Invalid(
        val reason: String,
    ) : BindAddressResult
}

/**
 * Strictly validates bind addresses so Cathode Bridge never binds to wildcard interfaces
 * (0.0.0.0 / ::), hostnames, or public routable IP addresses.
 *
 * Allowed ranges:
 * - Loopback: 127.0.0.0/8, ::1
 * - RFC 1918 Private LAN: 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16
 * - Tailscale / RFC 6598 CGNAT: 100.64.0.0/10
 * - IPv6 ULA: fc00::/7 (including Tailscale fd7a:115c:a1e0::/48)
 */
object BindAddressValidator {

    const val MIN_PORT = 1024
    const val MAX_PORT = 65535
    const val DEFAULT_HOST = "127.0.0.1"
    const val DEFAULT_PORT = 8765

    fun isValidPort(port: Int): Boolean = port in MIN_PORT..MAX_PORT

    fun validateHost(rawHost: String?): BindAddressResult {
        if (rawHost == null) {
            return BindAddressResult.Invalid("Bind host is required")
        }
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) {
            return BindAddressResult.Invalid("Bind host cannot be blank")
        }
        if (trimmed == "*" || trimmed == "0.0.0.0" || trimmed == "::" || trimmed == "::0") {
            return BindAddressResult.Invalid("Wildcard bind addresses are forbidden")
        }

        // Strip optional IPv6 brackets like [fd7a:115c:a1e0::1]
        val unwrapped = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }

        if (unwrapped.contains('%')) {
            return BindAddressResult.Invalid("Scoped link-local IPv6 addresses are not supported")
        }

        return if (unwrapped.contains(':')) {
            validateIpv6Literal(unwrapped)
        } else {
            validateIpv4Literal(unwrapped)
        }
    }

    private fun validateIpv4Literal(literal: String): BindAddressResult {
        val parts = literal.split('.')
        if (parts.size != 4) {
            return BindAddressResult.Invalid("Host must be an explicit numeric IP address, not a hostname")
        }

        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) {
                return BindAddressResult.Invalid("Invalid IPv4 literal: $literal")
            }
            if (part.length > 1 && part[0] == '0') {
                return BindAddressResult.Invalid("Leading zeroes are not allowed in IPv4 literal: $literal")
            }
            val value = part.toIntOrNull()
                ?: return BindAddressResult.Invalid("Invalid IPv4 octet: $part")
            if (value !in 0..255) {
                return BindAddressResult.Invalid("IPv4 octet out of range: $part")
            }
            octets[i] = value
        }

        val a = octets[0]
        val b = octets[1]
        val normalized = "${octets[0]}.${octets[1]}.${octets[2]}.${octets[3]}"

        if (a == 0) {
            return BindAddressResult.Invalid("Wildcard or unspecified IPv4 address is forbidden: $normalized")
        }

        val category = when {
            // 127.0.0.0/8 loopback
            a == 127 -> AddressCategory.LOOPBACK
            // 100.64.0.0/10 Tailscale / RFC 6598 CGNAT
            a == 100 && b in 64..127 -> AddressCategory.TAILSCALE
            // 10.0.0.0/8 private LAN
            a == 10 -> AddressCategory.PRIVATE_LAN
            // 172.16.0.0/12 private LAN
            a == 172 && b in 16..31 -> AddressCategory.PRIVATE_LAN
            // 192.168.0.0/16 private LAN
            a == 192 && b == 168 -> AddressCategory.PRIVATE_LAN
            else -> return BindAddressResult.Invalid(
                "IPv4 address $normalized is not loopback, RFC 1918 private LAN, or Tailscale (100.64.0.0/10)",
            )
        }

        return BindAddressResult.Valid(normalized, category)
    }

    private fun validateIpv6Literal(literal: String): BindAddressResult {
        if (!isStrictIpv6Syntax(literal)) {
            return BindAddressResult.Invalid("Invalid IPv6 literal: $literal")
        }

        // Strict syntax check above guarantees numeric IPv6 only (never triggers DNS).
        val address = try {
            InetAddress.getByName(literal)
        } catch (_: Exception) {
            return BindAddressResult.Invalid("Failed to parse IPv6 literal: $literal")
        }

        if (address !is Inet6Address) {
            return BindAddressResult.Invalid("IPv4-mapped IPv6 addresses are not permitted")
        }

        val bytes = address.address
        if (bytes.size != 16) {
            return BindAddressResult.Invalid("Invalid IPv6 byte length")
        }

        if (address.isAnyLocalAddress) {
            return BindAddressResult.Invalid("Wildcard IPv6 address :: is forbidden")
        }
        if (address.isMulticastAddress || address.isLinkLocalAddress) {
            return BindAddressResult.Invalid("Multicast and link-local IPv6 addresses are not permitted")
        }

        val normalized = address.hostAddress ?: literal.lowercase()

        if (address.isLoopbackAddress) {
            return BindAddressResult.Valid(normalized, AddressCategory.LOOPBACK)
        }

        // Tailscale IPv6 ULA: fd7a:115c:a1e0::/48
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val b4 = bytes[4].toInt() and 0xFF
        val b5 = bytes[5].toInt() and 0xFF

        if (b0 == 0xFD && b1 == 0x7A && b2 == 0x11 && b3 == 0x5C && b4 == 0xA1 && b5 == 0xE0) {
            return BindAddressResult.Valid(normalized, AddressCategory.TAILSCALE)
        }

        // RFC 4193 Unique Local Address: fc00::/7 (first 7 bits == 1111110)
        if ((b0 and 0xFE) == 0xFC) {
            return BindAddressResult.Valid(normalized, AddressCategory.PRIVATE_LAN)
        }

        return BindAddressResult.Invalid(
            "IPv6 address $normalized is not loopback (::1) or Unique Local Address (fc00::/7 / Tailscale)",
        )
    }

    private fun isStrictIpv6Syntax(literal: String): Boolean {
        if (literal.length < 2 || literal.length > 39) return false
        if (literal.contains('.')) return false // disallow IPv4-mapped IPv6
        if (literal.contains(":::")) return false

        for (ch in literal) {
            val isHex = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
            if (!isHex && ch != ':') return false
        }

        val doubleColonIndex = literal.indexOf("::")
        if (doubleColonIndex != -1 && literal.indexOf("::", doubleColonIndex + 2) != -1) {
            return false // more than one ::
        }

        val groups = literal.split(':')
        val hasCompression = doubleColonIndex != -1
        if (!hasCompression && groups.size != 8) return false
        if (hasCompression && groups.size > 8) return false

        for (group in groups) {
            if (group.length > 4) return false
        }
        return true
    }
}
