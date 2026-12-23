package com.syncloud.party.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import com.syncloud.party.R
import com.syncloud.party.audio.DemoTrackGenerator
import com.syncloud.party.audio.LoudnessEngine
import com.syncloud.party.audio.SyncedAudioPlayer
import com.syncloud.party.net.LanDiscovery
import com.syncloud.party.net.SyncHostServer
import com.syncloud.party.net.SyncSpeakerClient
import com.syncloud.party.ui.MainActivity
import com.syncloud.party.util.AppRole
import com.syncloud.party.util.DiscoveredRoom
import com.syncloud.party.util.NetworkAddressOption
import com.syncloud.party.util.NetworkUtils
import com.syncloud.party.util.PlaybackState
import com.syncloud.party.util.SoundMode
import com.syncloud.party.util.SpeakerPeer
import com.syncloud.party.util.SyncClockEstimator
import com.syncloud.party.util.TrackInfo
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.random.Random

/**
 * Foreground service owning the SyncLoud engine (host server, speaker client,
 * synchronized PCM audio player, LAN discovery, WakeLock, and low-latency WifiLock).
 */
class SyncLoudService : Service() {
    companion object {
        private const val CHANNEL_ID = "syncloud_playback"
        private const val NOTIF_ID = 1001
        private const val ACTION_TOGGLE_PLAY = "com.syncloud.party.TOGGLE_PLAY"
        private const val ACTION_STOP_ALL = "com.syncloud.party.STOP_ALL"
        private const val SCHEDULE_LEAD_MS = 1100.0
    }

    data class UiSnapshot(
        val role: AppRole = AppRole.NONE,
        val roomCode: String = "",
        val hostName: String = "",
        val hostUrl: String = "",
        val addresses: List<NetworkAddressOption> = emptyList(),
        val selectedIp: String = "",
        val serverPort: Int = 8080,
        val serverRunning: Boolean = false,
        val serverVisits: Int = 0,
        val serverError: String = "",
        val trackTitle: String = "No track loaded",
        val durationMs: Long = 0L,
        val positionMs: Long = 0L,
        val isPlaying: Boolean = false,
        val loop: Boolean = true,
        val syncPulseActive: Boolean = false,
        val boostDb: Float = 6.0f,
        val speakerProtect: Boolean = true,
        val soundMode: SoundMode = SoundMode.PARTY_PUNCH,
        val muted: Boolean = false,
        val delayAdjustMs: Int = 0,
        val peers: List<SpeakerPeer> = emptyList(),
        val discoveredRooms: List<DiscoveredRoom> = emptyList(),
        val speakerConnectionState: String = "idle", // idle, connecting, connected, error
        val speakerStatusMessage: String = "",
        val downloadProgressPct: Int = 0,
        val rttMs: Double = 0.0,
        val offsetMs: Double = 0.0,
        val driftMs: Double = 0.0,
        val audioLevel: Float = 0.0f,
        val bluetoothWarning: Boolean = false,
        val isBusyLoadingTrack: Boolean = false
    )

    fun interface Listener {
        fun onSnapshot(snapshot: UiSnapshot)
    }

    fun interface PulseListener {
        fun onPulse()
    }

    inner class LocalBinder : Binder() {
        fun getService(): SyncLoudService = this@SyncLoudService
    }

    private val binder = LocalBinder()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val pulseListeners = CopyOnWriteArraySet<PulseListener>()

    private val clockEstimator = SyncClockEstimator()
    private lateinit var lanDiscovery: LanDiscovery
    private lateinit var audioPlayer: SyncedAudioPlayer
    private var hostServer: SyncHostServer? = null
    private var speakerClient: SyncSpeakerClient? = null
    private var ipWatchThread: Thread? = null

    @Volatile
    private var lastServerError: String = ""

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var role: AppRole = AppRole.NONE

    @Volatile
    private var roomCode: String = ""

    @Volatile
    private var hostName: String = ""

    @Volatile
    private var selectedIp: String = ""

    @Volatile
    private var currentTrack: TrackInfo? = null

    @Volatile
    private var playbackState: PlaybackState = PlaybackState()

    @Volatile
    private var peers: List<SpeakerPeer> = emptyList()

    @Volatile
    private var discoveredRooms: List<DiscoveredRoom> = emptyList()

    @Volatile
    private var boostDb: Float = 6.0f

    @Volatile
    private var speakerProtect: Boolean = true

    @Volatile
    private var soundMode: SoundMode = SoundMode.PARTY_PUNCH

    @Volatile
    private var muted: Boolean = false

    @Volatile
    private var delayAdjustMs: Int = 0

    @Volatile
    private var positionMs: Long = 0L

    @Volatile
    private var audioLevel: Float = 0f

    @Volatile
    private var speakerConnectionState: String = "idle"

    @Volatile
    private var speakerStatusMessage: String = ""

    @Volatile
    private var downloadProgressPct: Int = 0

    @Volatile
    private var isBusyLoadingTrack: Boolean = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        lanDiscovery = LanDiscovery(this)
        audioPlayer = SyncedAudioPlayer(
            hostNowProvider = {
                if (role == AppRole.HOST) SyncHostServer.hostNowMs()
                else clockEstimator.hostNowMs(SyncedAudioPlayer.localNowMs())
            },
            hostToLocalProvider = { targetHostMs ->
                if (role == AppRole.HOST) targetHostMs
                else clockEstimator.hostToLocalMs(targetHostMs)
            },
            onLevelUpdate = { lvl ->
                audioLevel = lvl
                emitSnapshot()
            },
            onPositionUpdate = { pos ->
                positionMs = pos
                emitSnapshot()
            },
            onPulseTick = {
                pulseListeners.forEach { it.onPulse() }
            },
            onTrackEnded = {
                if (role == AppRole.HOST && !playbackState.loop) {
                    playbackState = playbackState.copy(isPlaying = false, positionAtStartMs = 0L)
                    positionMs = 0L
                    hostServer?.updateTrackAndState(currentTrack, playbackState)
                    emitSnapshot()
                }
            }
        )
        hostName = Build.MODEL?.take(22)?.ifBlank { "Android Phone" } ?: "Android Phone"
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PLAY -> {
                if (role == AppRole.HOST) {
                    if (playbackState.isPlaying || playbackState.syncPulseActive) pauseHost()
                    else playHost()
                } else if (role == AppRole.SPEAKER) {
                    toggleMute()
                }
            }
            ACTION_STOP_ALL -> {
                leaveSession()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        leaveSession()
        audioPlayer.release()
        super.onDestroy()
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onSnapshot(buildSnapshot())
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun addPulseListener(listener: PulseListener) {
        pulseListeners.add(listener)
    }

    fun removePulseListener(listener: PulseListener) {
        pulseListeners.remove(listener)
    }

    fun getDeviceDefaultName(): String = hostName

    fun startHostMode() {
        leaveSession()
        role = AppRole.HOST
        roomCode = Random.nextInt(1000, 9999).toString()
        refreshNetworkAddresses()
        acquireLocks()
        promoteForeground("Hosting Room $roomCode", "Starting local sync server…")

        lastServerError = ""
        val server = SyncHostServer(
            context = this,
            roomCode = roomCode,
            hostName = hostName,
            onPeersChanged = { updated ->
                peers = updated
                updateNotification("Room $roomCode • ${updated.size + 1} speakers", currentTrack?.title ?: "Ready to sync")
                emitSnapshot()
            }
        )
        hostServer = server
        val port = try {
            server.start(8080)
        } catch (e: Throwable) {
            lastServerError = e.message ?: "Could not start local server"
            8080
        }

        if (lastServerError.isEmpty()) {
            lanDiscovery.startBroadcasting(
                roomCode = roomCode,
                hostName = hostName,
                portProvider = { port },
                trackTitleProvider = { currentTrack?.title ?: "SyncLoud Party" },
                peerCountProvider = { peers.size }
            )
        }

        startIpWatcher()

        // Generate the built-in 124 BPM demo beat immediately so users can test in 1 tap.
        loadDemoTrack(autoPlay = false)
        emitSnapshot()
    }

    private fun startIpWatcher() {
        stopIpWatcher()
        ipWatchThread = Thread({
            var lastKey = ""
            while (role == AppRole.HOST && !Thread.currentThread().isInterrupted) {
                try {
                    val addrs = NetworkUtils.getCandidateAddresses()
                    val key = addrs.joinToString(",") { "${it.interfaceName}=${it.ip}" }
                    if (selectedIp.isEmpty() || addrs.none { it.ip == selectedIp }) {
                        selectedIp = addrs.firstOrNull()?.ip ?: ""
                    }
                    if (key != lastKey) {
                        lastKey = key
                        emitSnapshot()
                    }
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
            }
        }, "SyncLoud-IpWatch").apply { start() }
    }

    private fun stopIpWatcher() {
        ipWatchThread?.interrupt()
        ipWatchThread = null
    }

    fun refreshNetworkAddresses() {
        val addrs = NetworkUtils.getCandidateAddresses()
        if (selectedIp.isEmpty() || addrs.none { it.ip == selectedIp }) {
            selectedIp = addrs.firstOrNull()?.ip ?: ""
        }
        emitSnapshot()
    }

    fun selectHostIp(ip: String) {
        selectedIp = ip
        emitSnapshot()
    }

    fun loadDemoTrack(autoPlay: Boolean = false) {
        if (role != AppRole.HOST) return
        isBusyLoadingTrack = true
        emitSnapshot()
        Thread({
            try {
                val outFile = File(cacheDir, "syncloud_demo_beat.wav")
                val durationMs = DemoTrackGenerator.generateWavFile(outFile)
                val track = TrackInfo(
                    id = "demo-${UUID.randomUUID().toString().take(6)}",
                    title = "SyncLoud Party Beat (124 BPM)",
                    mimeType = "audio/wav",
                    durationMs = durationMs,
                    sizeBytes = outFile.length(),
                    filePath = outFile.absolutePath,
                    sampleRate = DemoTrackGenerator.SAMPLE_RATE,
                    channelCount = DemoTrackGenerator.CHANNELS,
                    isDemo = true
                )
                applyLoadedHostTrack(track, autoPlay)
            } finally {
                isBusyLoadingTrack = false
                emitSnapshot()
            }
        }, "SyncLoud-DemoGen").start()
    }

    fun loadAudioUri(uri: Uri) {
        if (role != AppRole.HOST) return
        isBusyLoadingTrack = true
        emitSnapshot()
        Thread({
            try {
                val title = queryDisplayName(uri) ?: "Party Track"
                val mime = contentResolver.getType(uri)?.takeIf { it.startsWith("audio/") } ?: "audio/mpeg"
                val ext = when {
                    mime.contains("wav") -> "wav"
                    mime.contains("ogg") -> "ogg"
                    mime.contains("flac") -> "flac"
                    mime.contains("mp4") || mime.contains("m4a") || mime.contains("aac") -> "m4a"
                    else -> "mp3"
                }
                val dest = File(cacheDir, "host_active_track.$ext")
                contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(dest).use { fos -> inp.copyTo(fos, bufferSize = 32768) }
                } ?: return@Thread

                var durationMs = 0L
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(dest.absolutePath)
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                } catch (_: Throwable) {
                } finally {
                    try {
                        retriever.release()
                    } catch (_: Throwable) {
                    }
                }

                val track = TrackInfo(
                    id = "trk-${UUID.randomUUID().toString().take(8)}",
                    title = title.substringBeforeLast('.'),
                    mimeType = mime,
                    durationMs = durationMs.coerceAtLeast(1000L),
                    sizeBytes = dest.length(),
                    filePath = dest.absolutePath,
                    isDemo = false
                )
                applyLoadedHostTrack(track, autoPlay = false)
            } finally {
                isBusyLoadingTrack = false
                emitSnapshot()
            }
        }, "SyncLoud-Import").start()
    }

    private fun applyLoadedHostTrack(track: TrackInfo, autoPlay: Boolean) {
        audioPlayer.stop()
        currentTrack = track
        positionMs = 0L
        playbackState = playbackState.copy(
            trackId = track.id,
            trackTitle = track.title,
            mimeType = track.mimeType,
            durationMs = track.durationMs,
            sizeBytes = track.sizeBytes,
            isPlaying = false,
            syncPulseActive = false,
            positionAtStartMs = 0L,
            playAtHostMs = 0.0
        )
        hostServer?.updateTrackAndState(track, playbackState)
        updateNotification("Room $roomCode • ${peers.size + 1} speakers", track.title)
        if (autoPlay) playHost()
    }

    fun playHost() {
        val track = currentTrack ?: return
        val startHostMs = SyncHostServer.hostNowMs() + SCHEDULE_LEAD_MS
        val startPos = if (playbackState.durationMs > 0 && positionMs >= playbackState.durationMs - 200) {
            0L
        } else {
            positionMs
        }
        playbackState = playbackState.copy(
            isPlaying = true,
            syncPulseActive = false,
            playAtHostMs = startHostMs,
            positionAtStartMs = startPos
        )
        audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
        hostServer?.updateTrackAndState(track, playbackState)
        audioPlayer.startPlayback(track, playbackState)
        updateNotification("Playing • Room $roomCode", track.title)
        emitSnapshot()
    }

    fun pauseHost() {
        audioPlayer.stop()
        playbackState = playbackState.copy(
            isPlaying = false,
            syncPulseActive = false,
            positionAtStartMs = positionMs
        )
        hostServer?.updateTrackAndState(currentTrack, playbackState)
        updateNotification("Paused • Room $roomCode", currentTrack?.title ?: "Ready")
        emitSnapshot()
    }

    fun stopHostPlayback() {
        audioPlayer.stop()
        positionMs = 0L
        playbackState = playbackState.copy(
            isPlaying = false,
            syncPulseActive = false,
            positionAtStartMs = 0L,
            playAtHostMs = 0.0
        )
        hostServer?.updateTrackAndState(currentTrack, playbackState)
        emitSnapshot()
    }

    fun seekHost(targetMs: Long) {
        val track = currentTrack ?: return
        val clamped = targetMs.coerceIn(0L, track.durationMs.coerceAtLeast(1L))
        positionMs = clamped
        if (playbackState.isPlaying) {
            val startHostMs = SyncHostServer.hostNowMs() + 900.0
            playbackState = playbackState.copy(
                syncPulseActive = false,
                playAtHostMs = startHostMs,
                positionAtStartMs = clamped
            )
            hostServer?.updateTrackAndState(track, playbackState)
            audioPlayer.startPlayback(track, playbackState)
        } else {
            playbackState = playbackState.copy(positionAtStartMs = clamped)
            hostServer?.updateTrackAndState(track, playbackState)
        }
        emitSnapshot()
    }

    fun toggleLoop() {
        playbackState = playbackState.copy(loop = !playbackState.loop)
        if (role == AppRole.HOST) {
            hostServer?.updateTrackAndState(currentTrack, playbackState)
        }
        emitSnapshot()
    }

    fun toggleSyncPulseTest() {
        if (role != AppRole.HOST) return
        if (playbackState.syncPulseActive) {
            pauseHost()
            return
        }
        val startHostMs = SyncHostServer.hostNowMs() + 1000.0
        playbackState = playbackState.copy(
            isPlaying = false,
            syncPulseActive = true,
            syncPulseStartHostMs = startHostMs
        )
        audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
        hostServer?.updateTrackAndState(currentTrack, playbackState)
        audioPlayer.startSyncPulse(startHostMs)
        emitSnapshot()
    }

    fun kickPeer(peerId: String) {
        hostServer?.kickPeer(peerId)
    }

    fun toggleMutePeer(peerId: String) {
        hostServer?.toggleMutePeer(peerId)
    }

    fun enterSpeakerLobby() {
        if (role == AppRole.SPEAKER) return
        leaveSession()
        role = AppRole.SPEAKER
        speakerConnectionState = "idle"
        speakerStatusMessage = "Looking for rooms on Wi-Fi / hotspot…"
        lanDiscovery.startListening { list ->
            discoveredRooms = list
            emitSnapshot()
        }
        emitSnapshot()
    }

    fun connectToHost(ip: String, port: Int, customName: String) {
        if (role != AppRole.SPEAKER) {
            leaveSession()
            role = AppRole.SPEAKER
        }
        lanDiscovery.stopListening()
        acquireLocks()
        speakerConnectionState = "connecting"
        speakerStatusMessage = "Connecting to $ip:$port…"
        promoteForeground("SyncLoud Speaker", "Connecting to $ip:$port…")
        emitSnapshot()

        val chosenName = customName.trim().ifEmpty { hostName }.take(28)
        val client = SyncSpeakerClient(
            context = this,
            deviceName = chosenName,
            clockEstimator = clockEstimator,
            onConnected = { code, hName ->
                roomCode = code
                speakerConnectionState = "connected"
                speakerStatusMessage = "Synced to $hName (Room $code)"
                updateNotification("Speaker • Room $code", "Synced to $hName")
                emitSnapshot()
            },
            onDisconnected = { reason ->
                audioPlayer.stop()
                if (role == AppRole.SPEAKER) {
                    speakerConnectionState = "error"
                    speakerStatusMessage = reason
                    emitSnapshot()
                }
            },
            onStateReceived = { newState ->
                val prevTrackId = playbackState.trackId
                playbackState = newState
                if (newState.trackId != prevTrackId) {
                    currentTrack = null
                }
                if (newState.syncPulseActive) {
                    audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
                    audioPlayer.startSyncPulse(newState.syncPulseStartHostMs)
                } else if (newState.isPlaying) {
                    currentTrack?.let { trk ->
                        if (trk.id == newState.trackId) {
                            audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
                            audioPlayer.startPlayback(trk, newState)
                            speakerClient?.reportStatus("playing", downloadProgressPct, delayAdjustMs, muted)
                        }
                    }
                } else {
                    audioPlayer.stop()
                    positionMs = newState.positionAtStartMs
                    speakerClient?.reportStatus("ready", downloadProgressPct, delayAdjustMs, muted)
                }
                emitSnapshot()
            },
            onTrackDownloadProgress = { _, pct ->
                downloadProgressPct = pct
                emitSnapshot()
            },
            onTrackReady = { track ->
                currentTrack = track
                downloadProgressPct = 100
                if (playbackState.syncPulseActive) {
                    audioPlayer.startSyncPulse(playbackState.syncPulseStartHostMs)
                } else if (playbackState.isPlaying && playbackState.trackId == track.id) {
                    audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
                    audioPlayer.startPlayback(track, playbackState)
                    speakerClient?.reportStatus("playing", 100, delayAdjustMs, muted)
                }
                updateNotification("Speaker • Room $roomCode", track.title)
                emitSnapshot()
            },
            onClockUpdated = { _, _ ->
                emitSnapshot()
            },
            onRemoteMute = { isMuted ->
                muted = isMuted
                audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
                emitSnapshot()
            }
        )
        speakerClient = client
        client.connect(ip, port)
    }

    fun setBoostDb(db: Float) {
        boostDb = db.coerceIn(0f, 15f)
        audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
        if (role == AppRole.HOST) {
            playbackState = playbackState.copy(hostBoostDb = boostDb)
            hostServer?.broadcastState()
        }
        emitSnapshot()
    }

    fun setSpeakerProtect(enabled: Boolean) {
        speakerProtect = enabled
        audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
        if (role == AppRole.HOST) {
            playbackState = playbackState.copy(hostSpeakerProtect = enabled)
            hostServer?.broadcastState()
        }
        emitSnapshot()
    }

    fun setSoundMode(mode: SoundMode) {
        soundMode = mode
        audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
        if (role == AppRole.HOST) {
            playbackState = playbackState.copy(hostSoundMode = mode)
            hostServer?.broadcastState()
        }
        emitSnapshot()
    }

    fun setDelayAdjustMs(ms: Int) {
        delayAdjustMs = ms.coerceIn(-250, 250)
        audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
        if (role == AppRole.SPEAKER && speakerConnectionState == "connected") {
            val st = if (playbackState.isPlaying) "playing" else "ready"
            speakerClient?.reportStatus(st, downloadProgressPct, delayAdjustMs, muted)
        }
        emitSnapshot()
    }

    fun toggleMute() {
        muted = !muted
        audioPlayer.updateAudioParams(boostDb, speakerProtect, soundMode, muted, delayAdjustMs)
        if (role == AppRole.SPEAKER && speakerConnectionState == "connected") {
            val st = if (playbackState.isPlaying) "playing" else "ready"
            speakerClient?.reportStatus(st, downloadProgressPct, delayAdjustMs, muted)
        }
        emitSnapshot()
    }

    fun leaveSession() {
        stopIpWatcher()
        audioPlayer.stop()
        lanDiscovery.stopBroadcasting()
        lanDiscovery.stopListening()
        hostServer?.stop()
        hostServer = null
        speakerClient?.disconnect()
        speakerClient = null
        releaseLocks()
        role = AppRole.NONE
        roomCode = ""
        lastServerError = ""
        peers = emptyList()
        discoveredRooms = emptyList()
        currentTrack = null
        playbackState = PlaybackState()
        positionMs = 0L
        audioLevel = 0f
        downloadProgressPct = 0
        speakerConnectionState = "idle"
        speakerStatusMessage = ""
        clockEstimator.reset()
        stopForegroundCompat()
        emitSnapshot()
    }

    private fun buildSnapshot(): UiSnapshot {
        val server = hostServer
        val port = server?.actualPort ?: 8080
        val addrs = if (role == AppRole.HOST) NetworkUtils.getCandidateAddresses() else emptyList()
        val ip = selectedIp.ifEmpty { addrs.firstOrNull()?.ip ?: "" }
        val url = if (ip.isNotEmpty()) "http://$ip:$port/" else "Connect to Wi-Fi or turn on Hotspot"
        val err = lastServerError.ifEmpty { server?.lastError ?: "" }
        return UiSnapshot(
            role = role,
            roomCode = roomCode,
            hostName = hostName,
            hostUrl = url,
            addresses = addrs,
            selectedIp = ip,
            serverPort = port,
            serverRunning = server?.isRunning == true,
            serverVisits = server?.httpVisitCount ?: 0,
            serverError = err,
            trackTitle = currentTrack?.title ?: playbackState.trackTitle,
            durationMs = currentTrack?.durationMs ?: playbackState.durationMs,
            positionMs = positionMs,
            isPlaying = playbackState.isPlaying,
            loop = playbackState.loop,
            syncPulseActive = playbackState.syncPulseActive,
            boostDb = boostDb,
            speakerProtect = speakerProtect,
            soundMode = soundMode,
            muted = muted,
            delayAdjustMs = delayAdjustMs,
            peers = peers,
            discoveredRooms = discoveredRooms,
            speakerConnectionState = speakerConnectionState,
            speakerStatusMessage = speakerStatusMessage,
            downloadProgressPct = downloadProgressPct,
            rttMs = if (clockEstimator.bestRttMs.isFinite()) clockEstimator.bestRttMs else 0.0,
            offsetMs = clockEstimator.offsetMs,
            driftMs = audioPlayer.currentDriftMs,
            audioLevel = audioLevel,
            bluetoothWarning = LoudnessEngine.isBluetoothOutputActive(this),
            isBusyLoadingTrack = isBusyLoadingTrack
        )
    }

    private fun emitSnapshot() {
        val snap = buildSnapshot()
        for (l in listeners) {
            l.onSnapshot(snap)
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SyncLoud::AudioWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) wakeLock?.acquire(4 * 60 * 60 * 1000L)
        } catch (_: Throwable) {
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "SyncLoud::WifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
        } catch (_: Throwable) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "SyncLoud Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps multi-phone audio sync active while your screen is off"
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SyncLoudService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wave_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun promoteForeground(title: String, text: String) {
        val notif = buildNotification(title, text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
        }
    }

    private fun updateNotification(title: String, text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(title, text))
        } catch (_: Throwable) {
        }
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
        }
    }
}
