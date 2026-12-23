package com.syncloud.party.util

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {
    /**
     * Enumerates usable local IPv4 addresses across Wi-Fi and Android hotspot interfaces
     * (works across OEMs where WifiManager.connectionInfo returns 0 in hotspot mode).
     */
    fun getCandidateAddresses(): List<NetworkAddressOption> {
        val result = mutableListOf<NetworkAddressOption>()
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") ||
                    name.startsWith("tun") || name.startsWith("dummy")
                ) {
                    continue
                }
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (!isPrivateOrLanIp(ip)) continue

                    val isHotspotIp = ip.startsWith("192.168.43.") ||
                        ip.startsWith("192.168.49.") ||
                        ip.startsWith("192.168.137.") ||
                        name.startsWith("ap") ||
                        name.startsWith("swlan") ||
                        name.startsWith("softap")

                    val priority = when {
                        name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 100
                        isHotspotIp -> 95
                        name.startsWith("wlan") -> 90
                        name.startsWith("p2p") -> 80
                        name.startsWith("eth") -> 75
                        else -> 50
                    }
                    result.add(NetworkAddressOption(intf.name, ip, priority, isHotspotIp))
                }
            }
        } catch (_: Exception) {
            // Best-effort enumeration
        }
        return result.sortedByDescending { it.priority }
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
