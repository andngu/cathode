package dev.cathode.bridge.config

import java.net.InetAddress
import java.net.NetworkInterface

data class DiscoveredAddress(
    val interfaceName: String,
    val host: String,
    val category: AddressCategory,
) {
    fun displayLabel(): String = "$host  (${category.displayName} • $interfaceName)"
}

object NetworkInterfaceDiscoverer {

    fun discoverAllowedAddresses(): List<DiscoveredAddress> {
        val discovered = LinkedHashMap<String, DiscoveredAddress>()

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    val raw = addr.hostAddress?.substringBefore('%') ?: continue
                    val validation = BindAddressValidator.validateHost(raw)
                    if (validation is BindAddressResult.Valid) {
                        discovered.putIfAbsent(
                            validation.normalizedHost,
                            DiscoveredAddress(
                                interfaceName = iface.name,
                                host = validation.normalizedHost,
                                category = validation.category,
                            ),
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through and guarantee loopback entry.
        }

        discovered.putIfAbsent(
            BindAddressValidator.DEFAULT_HOST,
            DiscoveredAddress(
                interfaceName = "lo",
                host = BindAddressValidator.DEFAULT_HOST,
                category = AddressCategory.LOOPBACK,
            ),
        )

        return discovered.values.sortedWith(
            compareBy<DiscoveredAddress> { categorySortOrder(it.category) }
                .thenBy { it.interfaceName }
                .thenBy { it.host },
        )
    }

    /**
     * Checks whether the given validated numeric IP literal is currently assigned to an active
     * local network interface so the server never falls back to a wildcard bind.
     */
    fun isHostAssignedLocally(validatedHost: String): Boolean {
        val targetBytes = try {
            InetAddress.getByName(validatedHost).address
        } catch (_: Exception) {
            return false
        }

        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr.address.contentEquals(targetBytes)) {
                        return true
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun categorySortOrder(category: AddressCategory): Int = when (category) {
        AddressCategory.TAILSCALE -> 0
        AddressCategory.PRIVATE_LAN -> 1
        AddressCategory.LOOPBACK -> 2
    }
}
