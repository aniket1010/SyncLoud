package com.syncloud.party.net

import android.content.Context
import android.os.SystemClock
import com.syncloud.party.util.PlaybackState
import com.syncloud.party.util.SoundMode
import com.syncloud.party.util.SyncClockEstimator
import com.syncloud.party.util.TrackInfo
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native Android speaker WebSocket + HTTP track downloader client.
 * Performs Cristian/NTP clock synchronization over TCP_NODELAY WebSocket.
 */
class SyncSpeakerClient(
    private val context: Context,
    private val deviceName: String,
    private val clockEstimator: SyncClockEstimator,
    private val onConnected: (roomCode: String, hostName: String) -> Unit,
    private val onDisconnected: (reason: String) -> Unit,
    private val onStateReceived: (PlaybackState) -> Unit,
    private val onTrackDownloadProgress: (trackId: String, pct: Int) -> Unit,
    private val onTrackReady: (TrackInfo) -> Unit,
    private val onClockUpdated: (rttMs: Double, offsetMs: Double) -> Unit,
    private val onRemoteMute: (Boolean) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var wsThread: Thread? = null
    private var pingThread: Thread? = null
    private var downloadThread: Thread? = null

    @Volatile
    private var hostIp: String = ""

    @Volatile
    private var hostPort: Int = 8080

    @Volatile
    private var activeDownloadedTrackId: String = ""

    @Volatile
    private var currentStatus: String = "ready"

    @Volatile
    private var currentProgress: Int = 0

    @Volatile
    private var currentDelayAdjust: Int = 0

    @Volatile
    private var currentMuted: Boolean = false

    fun connect(ip: String, port: Int) {
        disconnect()
        hostIp = ip
        hostPort = port
        activeDownloadedTrackId = ""
        clockEstimator.reset()
        running.set(true)

        wsThread = Thread({
            var closeReason = "Disconnected from host"
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(ip, port), 5000)
                s.soTimeout = 0
                socket = s

                val input = BufferedInputStream(s.getInputStream(), 16384)
                val out = BufferedOutputStream(s.getOutputStream(), 16384)
                output = out

                val clientKey = WebSocketCodec.generateClientKey()
                val req = buildString {
                    append("GET /ws HTTP/1.1\r\n")
                    append("Host: $ip:$port\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Key: $clientKey\r\n")
                    append("Sec-WebSocket-Version: 13\r\n")
                    append("\r\n")
                }
                out.write(req.toByteArray(Charsets.US_ASCII))
                out.flush()

                val statusLine = readLine(input) ?: throw IllegalStateException("No HTTP response")
                if (!statusLine.contains("101")) {
                    throw IllegalStateException("Handshake failed: $statusLine")
                }
                while (true) {
                    val h = readLine(input) ?: break
                    if (h.isEmpty()) break
                }

                // Send hello identification
                sendJson(
                    JSONObject()
                        .put("type", "hello")
                        .put("name", deviceName)
                        .put("kind", "APP")
                )

                startPingLoop()

                while (running.get()) {
                    val frame = WebSocketCodec.readMessage(input) { pingPayload ->
                        try {
                            WebSocketCodec.writePong(out, pingPayload, mask = true)
                        } catch (_: Throwable) {
                        }
                    } ?: break

                    if (frame.opcode != WebSocketCodec.OPCODE_TEXT) continue
                    val recvMs = localNowMs()
                    val json = try {
                        JSONObject(frame.asText())
                    } catch (_: Throwable) {
                        continue
                    }

                    when (json.optString("type")) {
                        "pong" -> {
                            val t0 = json.optDouble("t0", -1.0)
                            val t1 = json.optDouble("t1", -1.0)
                            val t2 = json.optDouble("t2", -1.0)
                            if (t0 >= 0 && t1 >= 0 && t2 >= 0) {
                                if (clockEstimator.addSample(t0, t1, t2, recvMs)) {
                                    onClockUpdated(clockEstimator.bestRttMs, clockEstimator.offsetMs)
                                }
                            }
                        }
                        "welcome" -> {
                            val roomCode = json.optString("roomCode", "----")
                            val hostName = json.optString("hostName", "Host")
                            onConnected(roomCode, hostName)
                            json.optJSONObject("state")?.let { handleStateObject(it) }
                        }
                        "state" -> {
                            json.optJSONObject("state")?.let { handleStateObject(it) }
                        }
                        "mute_cmd" -> {
                            val m = json.optBoolean("muted", false)
                            currentMuted = m
                            onRemoteMute(m)
                            reportStatus(if (m) "muted" else currentStatus, currentProgress, currentDelayAdjust, m)
                        }
                        "kick" -> {
                            closeReason = json.optString("reason", "Removed by host")
                            running.set(false)
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                closeReason = e.message ?: "Unable to connect to $ip:$port"
            } finally {
                val wasRunning = running.getAndSet(false)
                stopPingAndDownload()
                try {
                    socket?.close()
                } catch (_: Throwable) {
                }
                socket = null
                output = null
                if (wasRunning || closeReason.isNotEmpty()) {
                    onDisconnected(closeReason)
                }
            }
        }, "SyncLoud-WSClient").apply { start() }
    }

    fun disconnect() {
        running.set(false)
        stopPingAndDownload()
        output?.let { out ->
            try {
                WebSocketCodec.writeClose(out, mask = true)
            } catch (_: Throwable) {
            }
        }
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
        output = null
        wsThread?.interrupt()
        wsThread = null
    }

    fun reportStatus(status: String, progressPct: Int, delayAdjustMs: Int, muted: Boolean) {
        currentStatus = status
        currentProgress = progressPct
        currentDelayAdjust = delayAdjustMs
        currentMuted = muted
        sendJson(
            JSONObject()
                .put("type", "status")
                .put("status", if (muted) "muted" else status)
                .put("progress", progressPct.coerceIn(0, 100))
                .put("rtt", if (clockEstimator.bestRttMs.isFinite()) clockEstimator.bestRttMs else 0.0)
                .put("offset", clockEstimator.offsetMs)
                .put("delayAdjust", delayAdjustMs)
                .put("muted", muted)
        )
    }

    private fun handleStateObject(obj: JSONObject) {
        val state = PlaybackState(
            trackId = obj.optString("trackId", ""),
            trackTitle = obj.optString("trackTitle", "No track"),
            mimeType = obj.optString("mimeType", "audio/wav"),
            durationMs = obj.optLong("durationMs", 0L),
            sizeBytes = obj.optLong("sizeBytes", 0L),
            isPlaying = obj.optBoolean("isPlaying", false),
            playAtHostMs = obj.optDouble("playAtHostMs", 0.0),
            positionAtStartMs = obj.optLong("positionAtStartMs", 0L),
            loop = obj.optBoolean("loop", true),
            syncPulseActive = obj.optBoolean("syncPulseActive", false),
            syncPulseStartHostMs = obj.optDouble("syncPulseStartHostMs", 0.0),
            hostBoostDb = obj.optDouble("hostBoostDb", 6.0).toFloat(),
            hostSpeakerProtect = obj.optBoolean("hostSpeakerProtect", true),
            hostSoundMode = SoundMode.fromId(obj.optString("hostSoundMode", "party"))
        )

        if (state.trackId.isNotEmpty() && state.trackId != activeDownloadedTrackId) {
            downloadTrack(state)
        }
        onStateReceived(state)
    }

    private fun downloadTrack(state: PlaybackState) {
        downloadThread?.interrupt()
        val targetId = state.trackId
        downloadThread = Thread({
            var conn: HttpURLConnection? = null
            try {
                reportStatus("buffering", 0, currentDelayAdjust, currentMuted)
                onTrackDownloadProgress(targetId, 0)

                val url = URL("http://$hostIp:$hostPort/audio/current?id=$targetId")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 15000
                    useCaches = false
                }
                if (conn.responseCode != 200) {
                    throw IllegalStateException("Track HTTP ${conn.responseCode}")
                }
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: state.sizeBytes.coerceAtLeast(1L)
                val cacheDir = File(context.cacheDir, "synced_tracks").apply { mkdirs() }
                // Clean old cached tracks
                cacheDir.listFiles()?.forEach { if (it.name != "track_$targetId") it.delete() }
                val dest = File(cacheDir, "track_$targetId")

                conn.inputStream.use { inp ->
                    FileOutputStream(dest).use { fos ->
                        val buf = ByteArray(32768)
                        var copied = 0L
                        var lastPct = -1
                        while (running.get() && !Thread.currentThread().isInterrupted) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            copied += n
                            val pct = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct >= lastPct + 10 || pct == 100) {
                                lastPct = pct
                                onTrackDownloadProgress(targetId, pct)
                                reportStatus("buffering", pct, currentDelayAdjust, currentMuted)
                            }
                        }
                    }
                }

                if (!running.get() || Thread.currentThread().isInterrupted) return@Thread
                activeDownloadedTrackId = targetId
                val info = TrackInfo(
                    id = targetId,
                    title = state.trackTitle,
                    mimeType = state.mimeType,
                    durationMs = state.durationMs,
                    sizeBytes = dest.length(),
                    filePath = dest.absolutePath
                )
                onTrackDownloadProgress(targetId, 100)
                reportStatus(if (state.isPlaying) "playing" else "ready", 100, currentDelayAdjust, currentMuted)
                onTrackReady(info)
            } catch (_: Throwable) {
                if (running.get()) {
                    reportStatus("error", 0, currentDelayAdjust, currentMuted)
                }
            } finally {
                conn?.disconnect()
            }
        }, "SyncLoud-Download").apply { start() }
    }

    private fun startPingLoop() {
        pingThread?.interrupt()
        pingThread = Thread({
            // Initial rapid burst for fast, tight lock
            for (i in 0 until 10) {
                if (!running.get()) return@Thread
                sendPing()
                try {
                    Thread.sleep(90L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            var count = 0
            while (running.get() && !Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(2400L)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!running.get()) return@Thread
                sendPing()
                count++
                // Periodic micro-burst every ~30s counters crystal drift
                if (count % 12 == 0) {
                    repeat(4) {
                        if (!running.get()) return@Thread
                        try {
                            Thread.sleep(80L)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                        sendPing()
                    }
                    reportStatus(currentStatus, currentProgress, currentDelayAdjust, currentMuted)
                }
            }
        }, "SyncLoud-ClockSync").apply { start() }
    }

    private fun stopPingAndDownload() {
        pingThread?.interrupt()
        pingThread = null
        downloadThread?.interrupt()
        downloadThread = null
    }

    private fun sendPing() {
        sendJson(
            JSONObject()
                .put("type", "ping")
                .put("t0", localNowMs())
        )
    }

    private fun sendJson(obj: JSONObject) {
        val out = output ?: return
        try {
            WebSocketCodec.writeText(out, obj.toString(), mask = true)
        } catch (_: Throwable) {
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val ch = input.read()
            if (ch < 0) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(ch.toChar())
        }
    }

    companion object {
        fun localNowMs(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000.0
    }
}
