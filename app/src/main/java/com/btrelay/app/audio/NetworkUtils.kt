package com.btrelay.app.audio

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object NetworkUtils {
    data class HostPort(val host: String, val port: Int)

    /**
     * Picks the best active, multicast-capable IPv4 LAN interface (preferring Wi-Fi / Ethernet /
     * hotspot) so multicast sockets do not accidentally route over cellular data (rmnet*).
     */
    fun findLanNetworkInterface(): NetworkInterface? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            interfaces
                .filter { ni ->
                    ni.isUp && !ni.isLoopback && ni.supportsMulticast() &&
                        ni.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                }
                .minByOrNull { interfacePriority(it.name) }
        }.getOrNull()
    }

    /**
     * Returns directed subnet broadcast addresses (e.g., 192.168.1.255) for active LAN interfaces
     * plus 255.255.255.255, deduplicated. Helps discovery work across Android hotspots & strict routers.
     */
    fun getBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashMap<String, InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            interfaces
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { interfacePriority(it.name) }
                .forEach { ni ->
                    ni.interfaceAddresses.forEach { ia ->
                        val bcast = ia.broadcast
                        if (bcast is Inet4Address) {
                            bcast.hostAddress?.let { result[it] = bcast }
                        }
                    }
                }
        }
        runCatching {
            result.putIfAbsent("255.255.255.255", InetAddress.getByName("255.255.255.255"))
        }
        return result.values.toList()
    }

    fun isLocalIpv4Address(ip: String): Boolean {
        if (ip == "127.0.0.1" || ip == "::1") return true
        return runCatching {
            val nis = NetworkInterface.getNetworkInterfaces() ?: return false
            for (ni in nis) {
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && addr.hostAddress == ip) return true
                }
            }
            false
        }.getOrDefault(false)
    }

    fun parseHostAndPort(input: String, defaultPort: Int): HostPort {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return HostPort("", defaultPort)
        val lastColon = trimmed.lastIndexOf(':')
        // Support "192.168.1.42:5005" while avoiding IPv6 ambiguity.
        if (lastColon > 0 && trimmed.indexOf(':') == lastColon) {
            val hostPart = trimmed.substring(0, lastColon).trim()
            val portPart = trimmed.substring(lastColon + 1).trim().toIntOrNull()
            if (hostPart.isNotEmpty() && portPart != null && portPart in 1024..65535) {
                return HostPort(hostPart, portPart)
            }
        }
        return HostPort(trimmed, defaultPort)
    }

    private fun interfacePriority(name: String): Int = when {
        name.startsWith("wlan") -> 0
        name.startsWith("eth") -> 1
        name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 2
        name.startsWith("rndis") || name.startsWith("usb") -> 3
        name.startsWith("rmnet") || name.startsWith("ccmni") -> 9
        else -> 5
    }
}
