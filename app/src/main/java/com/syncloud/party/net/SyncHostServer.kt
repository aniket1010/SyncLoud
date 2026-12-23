package com.syncloud.party.net

import android.content.Context
import android.os.SystemClock
import com.syncloud.party.util.PlaybackState
import com.syncloud.party.util.SpeakerPeer
import com.syncloud.party.util.TrackInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-port embedded HTTP/1.1 + RFC-6455 WebSocket server hosted directly on the Android phone.
 *
 * Endpoints:
 * - GET /              -> Mobile browser join UI from assets/web/index.html
 * - GET /api/info      -> Room & track status JSON
 * - GET /audio/current -> Active track bytes with HTTP 206 Range support
 * - GET /ws            -> WebSocket sync/control channel
 */
class SyncHostServer(
    private val context: Context,
    private val roomCode: String,
    private val hostName: String,
    private val onPeersChanged: (List<SpeakerPeer>) -> Unit
) {
    private class PeerSession(
        val id: String,
        val socket: Socket,
        val out: OutputStream,
        @Volatile var peer: SpeakerPeer
    )

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val peers = ConcurrentHashMap<String, PeerSession>()

    @Volatile
    var actualPort: Int = 8080
        private set

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    var httpVisitCount: Int = 0
        private set

    @Volatile
    private var currentTrack: TrackInfo? = null

    @Volatile
    private var currentState: PlaybackState = PlaybackState()

    @Volatile
    private var webIndexBytes: ByteArray = ByteArray(0)

    fun start(preferredPort: Int = 8080): Int {
        if (running.get()) return actualPort
        loadWebAsset()
        lastError = ""
        httpVisitCount = 0

        var bound: ServerSocket? = null
        var bindErr = ""
        for (p in preferredPort..(preferredPort + 10)) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("0.0.0.0", p), 32)
                bound = ss
                actualPort = p
                break
            } catch (e: Exception) {
                bindErr = e.message ?: e.javaClass.simpleName
            }
        }
        val socket = bound ?: run {
            lastError = "Port bind failed: $bindErr"
            isRunning = false
            throw IllegalStateException(lastError)
        }
        serverSocket = socket
        running.set(true)
        isRunning = true

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = socket.accept()
                    client.tcpNoDelay = true
                    client.soTimeout = 0
                    executor.execute { handleConnection(client) }
                } catch (_: SocketException) {
                    break
                } catch (e: Throwable) {
                    lastError = e.message ?: e.javaClass.simpleName
                }
            }
            isRunning = false
        }, "SyncLoud-Accept").apply { start() }

        return actualPort
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        isRunning = false
        peers.values.forEach { session ->
            try {
                WebSocketCodec.writeClose(session.out, mask = false)
            } catch (_: Throwable) {
            }
            try {
                session.socket.close()
            } catch (_: Throwable) {
            }
        }
        peers.clear()
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        executor.shutdownNow()
        onPeersChanged(emptyList())
    }

    fun updateTrackAndState(track: TrackInfo?, state: PlaybackState) {
        currentTrack = track
        currentState = state
        broadcastState()
    }

    fun broadcastState() {
        val msg = buildStateJson("state").toString()
        broadcastText(msg)
    }

    fun broadcastPeers() {
        val msg = JSONObject()
            .put("type", "peers")
            .put("peers", buildPeersJson())
            .toString()
        broadcastText(msg)
    }

    fun getPeersSnapshot(): List<SpeakerPeer> = peers.values.map { it.peer }.sortedBy { it.name.lowercase() }

    fun getPeerCount(): Int = peers.size

    fun kickPeer(peerId: String) {
        val session = peers.remove(peerId) ?: return
        try {
            val kickMsg = JSONObject()
                .put("type", "kick")
                .put("reason", "Removed by host")
                .toString()
            WebSocketCodec.writeText(session.out, kickMsg, mask = false)
            WebSocketCodec.writeClose(session.out, mask = false)
        } catch (_: Throwable) {
        }
        try {
            session.socket.close()
        } catch (_: Throwable) {
        }
        notifyPeersUpdated()
    }

    fun toggleMutePeer(peerId: String) {
        val session = peers[peerId] ?: return
        val targetMute = !session.peer.muted
        session.peer = session.peer.copy(
            muted = targetMute,
            status = if (targetMute) "muted" else "ready"
        )
        try {
            val msg = JSONObject()
                .put("type", "mute_cmd")
                .put("muted", targetMute)
                .toString()
            WebSocketCodec.writeText(session.out, msg, mask = false)
        } catch (_: Throwable) {
        }
        notifyPeersUpdated()
    }

    private fun broadcastText(text: String) {
        val deadIds = mutableListOf<String>()
        for ((id, session) in peers) {
            try {
                WebSocketCodec.writeText(session.out, text, mask = false)
            } catch (_: Throwable) {
                deadIds.add(id)
            }
        }
        if (deadIds.isNotEmpty()) {
            deadIds.forEach { peers.remove(it) }
            notifyPeersUpdated()
        }
    }

    private fun notifyPeersUpdated() {
        val snap = getPeersSnapshot()
        onPeersChanged(snap)
        broadcastPeers()
    }

    private fun loadWebAsset() {
        webIndexBytes = try {
            context.assets.open("web/index.html").use { it.readBytes() }
        } catch (_: Throwable) {
            "<html><body style='background:#0b0d12;color:#fff;font-family:sans-serif;padding:24px'><h2>SyncLoud</h2><p>Web join asset missing.</p></body></html>".toByteArray(Charsets.UTF_8)
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream(), 16384)
            val output = BufferedOutputStream(socket.getOutputStream(), 16384)

            val requestLine = readHttpLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            var fullPath = parts[1]
            if (fullPath.startsWith("http://", ignoreCase = true) ||
                fullPath.startsWith("https://", ignoreCase = true)
            ) {
                val afterScheme = fullPath.substringAfter("://")
                val slashIdx = afterScheme.indexOf('/')
                fullPath = if (slashIdx >= 0) afterScheme.substring(slashIdx) else "/"
            }
            val path = fullPath.substringBefore("?")

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readHttpLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (path == "/ws" && headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                val key = headers["sec-websocket-key"] ?: return
                handleWebSocket(socket, input, output, key)
                return
            }

            when (path) {
                "/", "/index.html" -> {
                    httpVisitCount++
                    onPeersChanged(getPeersSnapshot())
                    serveHtml(output, method == "HEAD")
                }
                "/api/info" -> serveInfo(output, method == "HEAD")
                "/audio/current" -> serveAudio(output, headers["range"], method == "HEAD")
                "/favicon.ico" -> {
                    writeHttpHeaders(output, 204, "No Content", "image/x-icon", 0L)
                    output.flush()
                }
                else -> {
                    val body = "Not Found".toByteArray(Charsets.UTF_8)
                    writeHttpHeaders(output, 404, "Not Found", "text/plain; charset=utf-8", body.size.toLong())
                    if (method != "HEAD") output.write(body)
                    output.flush()
                }
            }
        } catch (_: Throwable) {
        } finally {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun serveHtml(output: OutputStream, headOnly: Boolean) {
        val body = webIndexBytes
        writeHttpHeaders(
            output,
            200,
            "OK",
            "text/html; charset=utf-8",
            body.size.toLong(),
            extraHeaders = mapOf("Cache-Control" to "no-store")
        )
        if (!headOnly) output.write(body)
        output.flush()
    }

    private fun serveInfo(output: OutputStream, headOnly: Boolean) {
        val track = currentTrack
        val json = JSONObject()
            .put("app", "SyncLoud")
            .put("roomCode", roomCode)
            .put("hostName", hostName)
            .put("hostNowMs", hostNowMs())
            .put("peerCount", peers.size)
            .put("state", stateToJson(currentState))
        if (track != null) {
            json.put(
                "track",
                JSONObject()
                    .put("id", track.id)
                    .put("title", track.title)
                    .put("mimeType", track.mimeType)
                    .put("durationMs", track.durationMs)
                    .put("sizeBytes", track.sizeBytes)
            )
        }
        val body = json.toString().toByteArray(Charsets.UTF_8)
        writeHttpHeaders(
            output,
            200,
            "OK",
            "application/json; charset=utf-8",
            body.size.toLong(),
            extraHeaders = mapOf(
                "Cache-Control" to "no-store",
                "Access-Control-Allow-Origin" to "*"
            )
        )
        if (!headOnly) output.write(body)
        output.flush()
    }

    private fun serveAudio(output: OutputStream, rangeHeader: String?, headOnly: Boolean) {
        val track = currentTrack
        val file = track?.filePath?.let { File(it) }
        if (track == null || file == null || !file.exists()) {
            val body = "No track loaded".toByteArray(Charsets.UTF_8)
            writeHttpHeaders(output, 404, "Not Found", "text/plain; charset=utf-8", body.size.toLong())
            if (!headOnly) output.write(body)
            output.flush()
            return
        }

        val total = file.length()
        val range = HttpRangeParser.parse(rangeHeader, total)
        if (range == null) {
            writeHttpHeaders(
                output,
                416,
                "Range Not Satisfiable",
                track.mimeType,
                0L,
                extraHeaders = mapOf("Content-Range" to "bytes */$total")
            )
            output.flush()
            return
        }

        val extra = mutableMapOf(
            "Accept-Ranges" to "bytes",
            "Cache-Control" to "no-store",
            "ETag" to "\"${track.id}\"",
            "Access-Control-Allow-Origin" to "*"
        )
        if (range.isPartial) {
            extra["Content-Range"] = "bytes ${range.start}-${range.end}/$total"
            writeHttpHeaders(output, 206, "Partial Content", track.mimeType, range.contentLength, extra)
        } else {
            writeHttpHeaders(output, 200, "OK", track.mimeType, range.contentLength, extra)
        }
        output.flush()

        if (headOnly) return

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(range.start)
            val buf = ByteArray(32768)
            var remaining = range.contentLength
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = raf.read(buf, 0, toRead)
                if (n <= 0) break
                output.write(buf, 0, n)
                remaining -= n
            }
            output.flush()
        }
    }

    private fun handleWebSocket(
        socket: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        clientKey: String
    ) {
        val accept = WebSocketCodec.computeAcceptKey(clientKey)
        val response = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: $accept\r\n")
            append("\r\n")
        }
        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()

        val peerId = UUID.randomUUID().toString().substring(0, 8)
        val initialPeer = SpeakerPeer(
            id = peerId,
            name = "Android-$peerId",
            kind = "WEB",
            status = "connecting"
        )
        val session = PeerSession(peerId, socket, output, initialPeer)
        peers[peerId] = session

        val welcome = buildStateJson("welcome")
            .put("peerId", peerId)
            .put("roomCode", roomCode)
            .put("hostName", hostName)
            .put("peers", buildPeersJson())
        WebSocketCodec.writeText(output, welcome.toString(), mask = false)
        notifyPeersUpdated()

        try {
            while (running.get()) {
                val frame = WebSocketCodec.readMessage(input) { pingPayload ->
                    try {
                        WebSocketCodec.writePong(output, pingPayload, mask = false)
                    } catch (_: Throwable) {
                    }
                } ?: break

                if (frame.opcode != WebSocketCodec.OPCODE_TEXT) continue
                val t1 = hostNowMs()
                val json = try {
                    JSONObject(frame.asText())
                } catch (_: Throwable) {
                    continue
                }

                when (json.optString("type")) {
                    "ping" -> {
                        val t0 = json.optDouble("t0", 0.0)
                        val t2 = hostNowMs()
                        val pong = JSONObject()
                            .put("type", "pong")
                            .put("t0", t0)
                            .put("t1", t1)
                            .put("t2", t2)
                        WebSocketCodec.writeText(output, pong.toString(), mask = false)
                    }
                    "hello" -> {
                        val name = json.optString("name").trim().ifEmpty { "Speaker-$peerId" }.take(28)
                        val kind = if (json.optString("kind").equals("APP", ignoreCase = true)) "APP" else "WEB"
                        session.peer = session.peer.copy(name = name, kind = kind)
                        notifyPeersUpdated()
                    }
                    "status" -> {
                        val status = json.optString("status", session.peer.status).take(20)
                        val progress = json.optInt("progress", session.peer.progressPct).coerceIn(0, 100)
                        val rtt = json.optDouble("rtt", session.peer.rttMs)
                        val offset = json.optDouble("offset", session.peer.offsetMs)
                        val delayAdjust = json.optInt("delayAdjust", session.peer.delayAdjustMs).coerceIn(-250, 250)
                        val muted = json.optBoolean("muted", session.peer.muted)
                        session.peer = session.peer.copy(
                            status = if (muted) "muted" else status,
                            progressPct = progress,
                            rttMs = if (rtt.isFinite()) rtt else 0.0,
                            offsetMs = if (offset.isFinite()) offset else 0.0,
                            delayAdjustMs = delayAdjust,
                            muted = muted
                        )
                        notifyPeersUpdated()
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            if (peers.remove(peerId) != null) {
                notifyPeersUpdated()
            }
        }
    }

    private fun buildStateJson(type: String): JSONObject {
        return JSONObject()
            .put("type", type)
            .put("hostNowMs", hostNowMs())
            .put("state", stateToJson(currentState))
    }

    private fun stateToJson(s: PlaybackState): JSONObject {
        return JSONObject()
            .put("trackId", s.trackId)
            .put("trackTitle", s.trackTitle)
            .put("mimeType", s.mimeType)
            .put("durationMs", s.durationMs)
            .put("sizeBytes", s.sizeBytes)
            .put("isPlaying", s.isPlaying)
            .put("playAtHostMs", s.playAtHostMs)
            .put("positionAtStartMs", s.positionAtStartMs)
            .put("loop", s.loop)
            .put("syncPulseActive", s.syncPulseActive)
            .put("syncPulseStartHostMs", s.syncPulseStartHostMs)
            .put("hostBoostDb", s.hostBoostDb.toDouble())
            .put("hostSpeakerProtect", s.hostSpeakerProtect)
            .put("hostSoundMode", s.hostSoundMode.id)
    }

    private fun buildPeersJson(): JSONArray {
        val arr = JSONArray()
        for (p in getPeersSnapshot()) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("kind", p.kind)
                    .put("status", p.status)
                    .put("progress", p.progressPct)
                    .put("rtt", p.rttMs)
                    .put("delayAdjust", p.delayAdjustMs)
                    .put("muted", p.muted)
            )
        }
        return arr
    }

    private fun writeHttpHeaders(
        out: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        contentLength: Long,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(contentLength).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun readHttpLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val ch = input.read()
            if (ch < 0) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (ch == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(ch.toChar())
            if (sb.length > 8192) throw IllegalStateException("HTTP header line too long")
        }
    }

    companion object {
        fun hostNowMs(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000.0
    }
}
