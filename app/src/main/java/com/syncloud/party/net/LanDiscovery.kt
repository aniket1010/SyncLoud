package com.syncloud.party.net

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.syncloud.party.util.DiscoveredRoom
import com.syncloud.party.util.NetworkUtils
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight UDP LAN discovery so Android Speaker phones automatically see nearby SyncLoud hosts
 * on the same Wi-Fi or mobile hotspot without needing to type an IP address.
 */
class LanDiscovery(private val context: Context) {
    companion object {
        const val DISCOVERY_PORT = 47890
        private const val STALE_MS = 6500L
    }

    private val broadcasting = AtomicBoolean(false)
    private var broadcastThread: Thread? = null

    private val listening = AtomicBoolean(false)
    private var listenThread: Thread? = null
    private var listenSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val rooms = ConcurrentHashMap<String, DiscoveredRoom>()

    fun startBroadcasting(
        roomCode: String,
        hostName: String,
        portProvider: () -> Int,
        trackTitleProvider: () -> String,
        peerCountProvider: () -> Int
    ) {
        stopBroadcasting()
        broadcasting.set(true)
        broadcastThread = Thread({
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket().apply { broadcast = true }
                while (broadcasting.get() && !Thread.currentThread().isInterrupted) {
                    val payload = JSONObject()
                        .put("app", "SyncLoud")
                        .put("roomCode", roomCode)
                        .put("hostName", hostName)
                        .put("port", portProvider())
                        .put("trackTitle", trackTitleProvider())
                        .put("peerCount", peerCountProvider())
                        .toString()
                        .toByteArray(Charsets.UTF_8)

                    val targets = NetworkUtils.getBroadcastAddresses()
                    for (addrStr in targets) {
                        try {
                            val addr = InetAddress.getByName(addrStr)
                            sock.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                        } catch (_: Throwable) {
                        }
                    }
                    Thread.sleep(1600L)
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
            } finally {
                try {
                    sock?.close()
                } catch (_: Throwable) {
                }
            }
        }, "SyncLoud-Beacon").apply { start() }
    }

    fun stopBroadcasting() {
        broadcasting.set(false)
        broadcastThread?.interrupt()
        broadcastThread = null
    }

    fun startListening(onRoomsUpdated: (List<DiscoveredRoom>) -> Unit) {
        stopListening()
        rooms.clear()
        listening.set(true)
        acquireMulticastLock()

        listenThread = Thread({
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DISCOVERY_PORT))
                    soTimeout = 1500
                }
                listenSocket = sock
                val buf = ByteArray(1024)

                while (listening.get() && !Thread.currentThread().isInterrupted) {
                    var changed = false
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val senderIp = packet.address.hostAddress ?: continue
                        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        val json = JSONObject(text)
                        if (json.optString("app") == "SyncLoud") {
                            val roomCode = json.optString("roomCode", "----")
                            val port = json.optInt("port", 8080)
                            val key = "$senderIp:$port"
                            rooms[key] = DiscoveredRoom(
                                roomCode = roomCode,
                                hostName = json.optString("hostName", "Host"),
                                hostIp = senderIp,
                                port = port,
                                trackTitle = json.optString("trackTitle", "Party track"),
                                peerCount = json.optInt("peerCount", 0),
                                lastSeenMs = SystemClock.elapsedRealtime()
                            )
                            changed = true
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                    } catch (_: Throwable) {
                    }

                    val now = SystemClock.elapsedRealtime()
                    val expired = rooms.entries.filter { now - it.value.lastSeenMs > STALE_MS }.map { it.key }
                    if (expired.isNotEmpty()) {
                        expired.forEach { rooms.remove(it) }
                        changed = true
                    }
                    if (changed) {
                        onRoomsUpdated(rooms.values.sortedByDescending { it.lastSeenMs })
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    listenSocket?.close()
                } catch (_: Throwable) {
                }
                listenSocket = null
                releaseMulticastLock()
            }
        }, "SyncLoud-Discovery").apply { start() }
    }

    fun stopListening() {
        listening.set(false)
        try {
            listenSocket?.close()
        } catch (_: Throwable) {
        }
        listenSocket = null
        listenThread?.interrupt()
        listenThread = null
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("SyncLoudDiscovery").apply {
                    setReferenceCounted(false)
                }
            }
            multicastLock?.acquire()
        } catch (_: Throwable) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Throwable) {
        }
    }
}
