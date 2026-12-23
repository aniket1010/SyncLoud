package com.syncloud.party.util

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {
    /**
     * Enumerates usable local IPv4 addresses across Wi-Fi and Android hotspot interfaces
     * (works across OEMs where WifiManager.connectionInfo returns 0 in hotspot mode).
     */
    private val BLOCKED_PREFIXES = listOf(
        "rmnet", "r_rmnet", "v4-rmnet", "ccmni", "clat", "v4-clat",
        "epdg", "pdp", "wwan", "tun", "tap", "dummy", "lo",
        "rndis", "usb", "ncm", "sit", "ip6", "vti", "xfrm", "ifb"
    )

    fun getCandidateAddresses(): List<NetworkAddressOption> {
        val result = mutableListOf<NetworkAddressOption>()
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    classifyInterface(intf.name, ip)?.let { result.add(it) }
                }
            }
        } catch (_: Exception) {
            // Best-effort enumeration
        }
        return result.sortedWith(
            compareByDescending<NetworkAddressOption> { it.priority }
                .thenByDescending { it.isHotspotLikely }
                .thenBy { it.interfaceName }
        )
    }

    internal fun classifyInterface(rawName: String, ip: String): NetworkAddressOption? {
        val name = rawName.lowercase()
        if (BLOCKED_PREFIXES.any { name.startsWith(it) } || name.contains("rmnet") || name.contains("ccmni")) {
            return null
        }
        if (!isPrivateOrLanIp(ip)) return null

        val isApName = name.startsWith("ap") ||
            name.startsWith("swlan") ||
            name.startsWith("softap") ||
            name.startsWith("hotspot") ||
            name == "wlan1" ||
            name == "wlan2" ||
            name == "wlan3"

        val isHotspotIp = ip.startsWith("192.168.43.") ||
            ip.startsWith("192.168.49.") ||
            ip.startsWith("192.168.137.") ||
            isApName

        val priority = when {
            name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") || name.startsWith("hotspot") -> 100
            ip.startsWith("192.168.43.") || ip.startsWith("192.168.137.") -> 98
            name == "wlan1" || name == "wlan2" || name == "wlan3" -> 95
            ip.startsWith("192.168.49.") -> 94
            name.startsWith("wlan") -> 90
            name.startsWith("p2p") -> 80
            name.startsWith("eth") -> 75
            else -> 40
        }
        return NetworkAddressOption(rawName, ip, priority, isHotspotIp)
    }

    fun getBroadcastAddresses(): List<String> {
        val broadcasts = linkedSetOf("255.255.255.255")
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (ifAddr in intf.interfaceAddresses) {
                    val bcast = ifAddr.broadcast
                    if (bcast is Inet4Address && !bcast.isLoopbackAddress) {
                        bcast.hostAddress?.let { broadcasts.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return broadcasts.toList()
    }

    fun isPrivateOrLanIp(ip: String): Boolean {
        return ip.startsWith("192.168.") ||
            ip.startsWith("10.") ||
            Regex("^172\\.(1[6-9]|2\\d|3[0-1])\\.").containsMatchIn(ip)
    }

    fun normalizeHostInput(raw: String, defaultPort: Int = 8080): Pair<String, Int>? {
        val cleaned = raw.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .removePrefix("ws://")
            .removePrefix("wss://")
            .substringBefore("/")
            .trim()
        if (cleaned.isEmpty()) return null

        val parts = cleaned.split(":")
        val host = parts[0].trim()
        if (host.isEmpty()) return null
        val port = if (parts.size >= 2) {
            parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        } else {
            defaultPort
        }
        return host to port
    }
}
