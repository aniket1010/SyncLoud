package com.syncloud.party.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.syncloud.party.R
import com.syncloud.party.audio.LoudnessEngine
import com.syncloud.party.databinding.ActivityMainBinding
import com.syncloud.party.service.SyncLoudService
import com.syncloud.party.util.AppRole
import com.syncloud.party.util.NetworkUtils
import com.syncloud.party.util.QrCodeUtil
import com.syncloud.party.util.SoundMode
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var syncService: SyncLoudService? = null
    private var isBound = false
    private var lastQrUrl = ""
    private var lastPeersKey = ""
    private var lastRoomsKey = ""
    private var latestAddresses: List<com.syncloud.party.util.NetworkAddressOption> = emptyList()
    private var userSeekingPos = false
    private var userSeekingHostBoost = false
    private var userSeekingSpkBoost = false
    private var userSeekingSpkDelay = false

    private val pickAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            syncService?.loadAudioUri(uri)
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Service runs cleanly regardless; notification simply enhances background control */ }

    private val serviceListener = SyncLoudService.Listener { snapshot ->
        runOnUiThread { renderSnapshot(snapshot) }
    }

    private val pulseListener = SyncLoudService.PulseListener {
        runOnUiThread {
            binding.hostPulseView.triggerPulseFlash()
            binding.speakerPulseView.triggerPulseFlash()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? SyncLoudService.LocalBinder)?.getService() ?: return
            syncService = svc
            isBound = true
            if (binding.etSpeakerName.text.isNullOrBlank()) {
                binding.etSpeakerName.setText(svc.getDeviceDefaultName())
            }
            svc.addListener(serviceListener)
            svc.addPulseListener(pulseListener)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            syncService = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val svcIntent = Intent(this, SyncLoudService::class.java)
        startService(svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)

        requestNotificationPermissionIfNeeded()
        wireControls()
        binding.homePulseView.setAudioLevel(0.28f)
    }

    override fun onDestroy() {
        if (isBound) {
            syncService?.removeListener(serviceListener)
            syncService?.removePulseListener(pulseListener)
            try {
                unbindService(connection)
            } catch (_: Throwable) {
            }
            isBound = false
        }
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun wireControls() {
        // Home role picker
        binding.btnStartHost.setOnClickListener {
            syncService?.startHostMode()
        }
        binding.btnStartSpeaker.setOnClickListener {
            syncService?.enterSpeakerLobby()
        }

        // Host controls
        binding.btnHostBack.setOnClickListener { syncService?.leaveSession() }
        binding.btnHostPlayPause.setOnClickListener {
            val svc = syncService ?: return@setOnClickListener
            if (binding.btnHostPlayPause.text.toString().contains("PAUSE")) {
                svc.pauseHost()
            } else {
                svc.playHost()
            }
        }
        binding.btnHostStop.setOnClickListener { syncService?.stopHostPlayback() }
        binding.btnHostPulse.setOnClickListener { syncService?.toggleSyncPulseTest() }
        binding.btnPickAudio.setOnClickListener {
            pickAudioLauncher.launch(arrayOf("audio/*"))
        }
        binding.btnDemoTrack.setOnClickListener {
            syncService?.loadDemoTrack(autoPlay = false)
        }
        binding.switchLoop.setOnClickListener {
            syncService?.toggleLoop()
        }
        binding.btnHostMuteSelf.setOnClickListener {
            syncService?.toggleMute()
        }
        binding.btnHostMaxVol.setOnClickListener {
            LoudnessEngine.setMaxMediaVolume(this)
            toast("Media volume set to maximum")
        }
        binding.btnCopyUrl.setOnClickListener {
            val url = binding.tvHostUrl.text.toString()
            if (url.startsWith("http")) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SyncLoud URL", url))
                toast("Join link copied")
            }
        }
        binding.btnShareUrl.setOnClickListener {
            val url = binding.tvHostUrl.text.toString()
            if (url.startsWith("http")) {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "Join my SyncLoud party speaker on the same Wi-Fi/Hotspot: $url")
                }
                startActivity(Intent.createChooser(share, "Share SyncLoud room link"))
            }
        }
        binding.ivQrCode.setOnClickListener { showLargeQrDialog() }
        binding.btnTestUrl.setOnClickListener {
            val url = binding.tvHostUrl.text.toString()
            if (url.startsWith("http")) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                } catch (_: Throwable) {
                    toast("No browser app found to open $url")
                }
            } else {
                toast("Turn on Hotspot or Wi-Fi first")
            }
        }
        binding.btnSwitchIp.setOnClickListener { showIpPickerDialog() }
        binding.tvIpSwitcher.setOnClickListener {
            syncService?.refreshNetworkAddresses()
            toast("Refreshed local IP addresses")
        }

        binding.seekHostPos.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) binding.tvHostPos.text = formatMs(progress.toLong())
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { userSeekingPos = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeekingPos = false
                seekBar?.let { syncService?.seekHost(it.progress.toLong()) }
            }
        })

        binding.seekHostBoost.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    val db = p / 10f
                    binding.tvHostBoostDb.text = String.format(Locale.US, "+%.1f dB", db)
                    syncService?.setBoostDb(db)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { userSeekingHostBoost = true }
            override fun onStopTrackingTouch(sb: SeekBar?) { userSeekingHostBoost = false }
        })

        binding.chipHostParty.setOnClickListener { syncService?.setSoundMode(SoundMode.PARTY_PUNCH) }
        binding.chipHostClear.setOnClickListener { syncService?.setSoundMode(SoundMode.VOCAL_CLEAR) }
        binding.chipHostFlat.setOnClickListener { syncService?.setSoundMode(SoundMode.FLAT_BOOST) }

        binding.switchHostProtect.setOnClickListener {
            syncService?.setSpeakerProtect(binding.switchHostProtect.isChecked)
        }

        val nudgeHost = { delta: Int, reset: Boolean ->
            val current = parseDelayText(binding.tvHostDelay.text.toString())
            syncService?.setDelayAdjustMs(if (reset) 0 else current + delta)
        }
        binding.btnHostNudgeM10.setOnClickListener { nudgeHost(-10, false) }
        binding.btnHostNudgeM1.setOnClickListener { nudgeHost(-1, false) }
        binding.btnHostNudge0.setOnClickListener { nudgeHost(0, true) }
        binding.btnHostNudgeP1.setOnClickListener { nudgeHost(1, false) }
        binding.btnHostNudgeP10.setOnClickListener { nudgeHost(10, false) }

        // Speaker controls
        binding.btnSpeakerBack.setOnClickListener { syncService?.leaveSession() }
        binding.btnManualJoin.setOnClickListener {
            val raw = binding.etHostAddress.text.toString()
            val parsed = NetworkUtils.normalizeHostInput(raw, 8080)
            if (parsed == null) {
                toast("Enter host IP like 192.168.43.1:8080")
                return@setOnClickListener
            }
            val name = binding.etSpeakerName.text.toString()
            syncService?.connectToHost(parsed.first, parsed.second, name)
        }
        binding.btnSpeakerMute.setOnClickListener { syncService?.toggleMute() }
        binding.btnSpeakerMaxVol.setOnClickListener {
            LoudnessEngine.setMaxMediaVolume(this)
            toast("Media volume set to maximum")
        }
        binding.seekSpeakerBoost.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    val db = p / 10f
                    binding.tvSpeakerBoostDb.text = String.format(Locale.US, "+%.1f dB", db)
                    syncService?.setBoostDb(db)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { userSeekingSpkBoost = true }
            override fun onStopTrackingTouch(sb: SeekBar?) { userSeekingSpkBoost = false }
        })
        binding.switchSpeakerProtect.setOnClickListener {
            syncService?.setSpeakerProtect(binding.switchSpeakerProtect.isChecked)
        }
        binding.seekSpeakerDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    val delay = p - 250
                    binding.tvSpeakerDelay.text = formatDelay(delay)
                    syncService?.setDelayAdjustMs(delay)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { userSeekingSpkDelay = true }
            override fun onStopTrackingTouch(sb: SeekBar?) { userSeekingSpkDelay = false }
        })
        val nudgeSpk = { delta: Int, reset: Boolean ->
            val current = parseDelayText(binding.tvSpeakerDelay.text.toString())
            syncService?.setDelayAdjustMs(if (reset) 0 else current + delta)
        }
        binding.btnSpkNudgeM10.setOnClickListener { nudgeSpk(-10, false) }
        binding.btnSpkNudgeM1.setOnClickListener { nudgeSpk(-1, false) }
        binding.btnSpkNudge0.setOnClickListener { nudgeSpk(0, true) }
        binding.btnSpkNudgeP1.setOnClickListener { nudgeSpk(1, false) }
        binding.btnSpkNudgeP10.setOnClickListener { nudgeSpk(10, false) }
    }

    private fun renderSnapshot(s: SyncLoudService.UiSnapshot) {
        binding.homeView.visibility = if (s.role == AppRole.NONE) View.VISIBLE else View.GONE
        binding.hostView.visibility = if (s.role == AppRole.HOST) View.VISIBLE else View.GONE
        binding.speakerView.visibility = if (s.role == AppRole.SPEAKER) View.VISIBLE else View.GONE

        when (s.role) {
            AppRole.NONE -> {
                lastQrUrl = ""
                binding.homePulseView.setAudioLevel(0.28f)
            }
            AppRole.HOST -> renderHost(s)
            AppRole.SPEAKER -> {
                lastQrUrl = ""
                renderSpeaker(s)
            }
        }
    }

    private fun renderHost(s: SyncLoudService.UiSnapshot) {
        latestAddresses = s.addresses
        binding.tvHostRoomCode.text = "ROOM ${s.roomCode}"
        val totalSpeakers = s.peers.size + 1
        binding.tvHostPeerBadge.text = if (totalSpeakers == 1) "1 Speaker" else "$totalSpeakers Speakers"
        binding.tvHostBtWarn.visibility = if (s.bluetoothWarning) View.VISIBLE else View.GONE

        binding.hostPulseView.setAudioLevel(s.audioLevel)
        binding.tvHostTrackTitle.text = s.trackTitle
        binding.hostTrackSpinner.visibility = if (s.isBusyLoadingTrack) View.VISIBLE else View.GONE

        val dur = s.durationMs.coerceAtLeast(1L)
        binding.seekHostPos.max = dur.toInt()
        if (!userSeekingPos) {
            binding.seekHostPos.progress = s.positionMs.coerceIn(0L, dur).toInt()
            binding.tvHostPos.text = formatMs(s.positionMs)
        }
        binding.tvHostDur.text = formatMs(s.durationMs)

        binding.btnHostPlayPause.text = if (s.isPlaying) "PAUSE ALL" else "PLAY ALL"
        binding.btnHostPulse.text = if (s.syncPulseActive) "Stop Pulse" else "Sync Pulse"
        binding.btnHostMuteSelf.text = if (s.muted) "Unmute Host Phone" else "Mute Host Phone"
        binding.switchLoop.isChecked = s.loop

        // Server health pill
        if (s.serverError.isNotEmpty()) {
            binding.tvServerStatus.text = "Error: ${s.serverError.take(24)}"
            binding.tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_coral))
        } else if (s.serverRunning) {
            val visits = if (s.serverVisits == 1) "1 visit" else "${s.serverVisits} visits"
            binding.tvServerStatus.text = "Server ON • :${s.serverPort} • $visits"
            binding.tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_mint))
        } else {
            binding.tvServerStatus.text = "Server starting…"
            binding.tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        // QR & URL
        binding.tvHostUrl.text = s.hostUrl
        if (s.hostUrl.startsWith("http") && s.hostUrl != lastQrUrl) {
            lastQrUrl = s.hostUrl
            val bmp = QrCodeUtil.generate(s.hostUrl, 768)
            binding.ivQrCode.setImageBitmap(bmp)
        } else if (!s.hostUrl.startsWith("http")) {
            lastQrUrl = ""
            binding.ivQrCode.setImageDrawable(null)
        }
        binding.btnSwitchIp.visibility = if (s.addresses.size > 1) View.VISIBLE else View.GONE
        if (s.addresses.size > 1) {
            binding.tvIpSwitcher.text = "Active: ${s.selectedIp} (${s.addresses.size} IPs found — tap Switch IP if hotspot isn't selected)"
        } else if (s.addresses.isEmpty()) {
            binding.tvIpSwitcher.text = "No Wi-Fi/Hotspot IP detected yet — turn ON Hotspot or Wi-Fi (updates automatically)"
        } else {
            val a = s.addresses.first()
            binding.tvIpSwitcher.text = if (a.isHotspotLikely) {
                "Hotspot active on ${a.interfaceName} (${a.ip}) — zero internet needed!"
            } else {
                "Wi-Fi active on ${a.interfaceName} (${a.ip}) — tap to refresh"
            }
        }

        // Loudness & delay
        if (!userSeekingHostBoost) {
            binding.seekHostBoost.progress = (s.boostDb * 10f).roundToInt()
            binding.tvHostBoostDb.text = String.format(Locale.US, "+%.1f dB", s.boostDb)
        }
        binding.tvHostDelay.text = formatDelay(s.delayAdjustMs)
        if (binding.switchHostProtect.isChecked != s.speakerProtect) {
            binding.switchHostProtect.isChecked = s.speakerProtect
        }
        when (s.soundMode) {
            SoundMode.PARTY_PUNCH -> binding.chipHostParty.isChecked = true
            SoundMode.VOCAL_CLEAR -> binding.chipHostClear.isChecked = true
            SoundMode.FLAT_BOOST -> binding.chipHostFlat.isChecked = true
        }

        // Connected peers list (only rebuild when state changes, not on audio meter ticks)
        binding.tvNoPeers.visibility = if (s.peers.isEmpty()) View.VISIBLE else View.GONE
        val peersKey = s.peers.joinToString("|") {
            "${it.id}:${it.name}:${it.kind}:${it.status}:${it.progressPct}:${it.rttMs.roundToInt()}:${it.delayAdjustMs}:${it.muted}"
        }
        if (peersKey != lastPeersKey) {
            lastPeersKey = peersKey
            binding.peersContainer.removeAllViews()
            val inflater = LayoutInflater.from(this)
            for (peer in s.peers) {
                val row = inflater.inflate(R.layout.item_peer_row, binding.peersContainer, false)
                row.findViewById<TextView>(R.id.tvPeerName).text = peer.name
                row.findViewById<TextView>(R.id.tvPeerKind).text = peer.kind
                val statusTxt = when (peer.status) {
                    "buffering" -> "Loading ${peer.progressPct}%"
                    "playing" -> "Playing"
                    "muted" -> "Muted"
                    else -> "Ready"
                }
                val rttStr = if (peer.rttMs > 0.1) "${peer.rttMs.roundToInt()} ms" else "syncing"
                row.findViewById<TextView>(R.id.tvPeerMeta).text =
                    "$statusTxt • RTT $rttStr • Offset ${formatDelay(peer.delayAdjustMs)}"
                val muteBtn = row.findViewById<TextView>(R.id.btnPeerMute)
                muteBtn.text = if (peer.muted) "Unmute" else "Mute"
                muteBtn.setOnClickListener { syncService?.toggleMutePeer(peer.id) }
                row.findViewById<View>(R.id.btnPeerKick).setOnClickListener {
                    syncService?.kickPeer(peer.id)
                }
                binding.peersContainer.addView(row)
            }
        }
    }

    private fun renderSpeaker(s: SyncLoudService.UiSnapshot) {
        val connected = s.speakerConnectionState == "connected"
        binding.speakerLobbyCard.visibility = if (connected) View.GONE else View.VISIBLE
        binding.speakerActiveCard.visibility = if (connected) View.VISIBLE else View.GONE
        binding.speakerControlsCard.visibility = if (connected) View.VISIBLE else View.GONE
        binding.tvSpeakerBtWarn.visibility = if (connected && s.bluetoothWarning) View.VISIBLE else View.GONE

        binding.tvSpeakerStatePill.text = when (s.speakerConnectionState) {
            "connected" -> "SYNCED"
            "connecting" -> "CONNECTING"
            "error" -> "RETRY"
            else -> "SCANNING"
        }

        if (!connected) {
            binding.tvNoRooms.visibility = if (s.discoveredRooms.isEmpty()) View.VISIBLE else View.GONE
            if (s.speakerConnectionState == "error" && s.speakerStatusMessage.isNotEmpty()) {
                binding.tvNoRooms.text = s.speakerStatusMessage
            } else if (s.discoveredRooms.isEmpty()) {
                binding.tvNoRooms.text = "Scanning automatically… You can also enter the Host IP shown under the QR code."
            }
            val roomsKey = s.discoveredRooms.joinToString("|") {
                "${it.roomCode}:${it.hostIp}:${it.port}:${it.hostName}:${it.trackTitle}:${it.peerCount}"
            }
            if (roomsKey != lastRoomsKey) {
                lastRoomsKey = roomsKey
                binding.roomsContainer.removeAllViews()
                val inflater = LayoutInflater.from(this)
                for (room in s.discoveredRooms) {
                    val row = inflater.inflate(R.layout.item_room_row, binding.roomsContainer, false)
                    row.findViewById<TextView>(R.id.tvRoomTitle).text = "Room ${room.roomCode} • ${room.hostName}"
                    row.findViewById<TextView>(R.id.tvRoomSub).text =
                        "${room.hostIp}:${room.port} • ${room.trackTitle} • ${room.peerCount + 1} speakers"
                    row.setOnClickListener {
                        val name = binding.etSpeakerName.text.toString()
                        syncService?.connectToHost(room.hostIp, room.port, name)
                    }
                    binding.roomsContainer.addView(row)
                }
            }
            return
        }

        binding.speakerPulseView.setAudioLevel(s.audioLevel)
        binding.tvSpeakerTrackTitle.text = s.trackTitle
        binding.tvSpeakerStatusSub.text = when {
            s.muted -> "Muted on this phone"
            s.syncPulseActive -> "Sync Pulse Test active — align clicks!"
            s.downloadProgressPct in 1..99 -> "Buffering track (${s.downloadProgressPct}%)…"
            s.isPlaying -> "Playing in sync with host!"
            else -> s.speakerStatusMessage.ifEmpty { "Ready — waiting for host Play" }
        }
        binding.pbSpeakerDownload.visibility =
            if (s.downloadProgressPct in 1..99) View.VISIBLE else View.GONE
        binding.pbSpeakerDownload.progress = s.downloadProgressPct

        binding.tvSpeakerRtt.text = if (s.rttMs > 0.1) "${s.rttMs.roundToInt()} ms" else "—"
        binding.tvSpeakerDrift.text = String.format(Locale.US, "%+.0f ms", s.driftMs)
        binding.tvSpeakerRoom.text = s.roomCode.ifEmpty { "—" }
        binding.btnSpeakerMute.text = if (s.muted) "UNMUTE THIS SPEAKER" else "MUTE THIS SPEAKER"

        if (!userSeekingSpkBoost) {
            binding.seekSpeakerBoost.progress = (s.boostDb * 10f).roundToInt()
            binding.tvSpeakerBoostDb.text = String.format(Locale.US, "+%.1f dB", s.boostDb)
        }
        if (binding.switchSpeakerProtect.isChecked != s.speakerProtect) {
            binding.switchSpeakerProtect.isChecked = s.speakerProtect
        }
        if (!userSeekingSpkDelay) {
            binding.seekSpeakerDelay.progress = (s.delayAdjustMs + 250).coerceIn(0, 500)
            binding.tvSpeakerDelay.text = formatDelay(s.delayAdjustMs)
        }
    }

    private fun showLargeQrDialog() {
        val url = binding.tvHostUrl.text.toString()
        if (!url.startsWith("http")) return
        val bmp = QrCodeUtil.generate(url, 900) ?: return
        val iv = ImageView(this).apply {
            setImageBitmap(bmp)
            setBackgroundColor(Color.WHITE)
            setPadding(16, 16, 16, 16)
            adjustViewBounds = true
        }
        AlertDialog.Builder(this)
            .setTitle("Scan with Camera or Google Lens")
            .setMessage("$url\n(Connect friend to this phone's Hotspot first)")
            .setView(iv)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showIpPickerDialog() {
        if (latestAddresses.isEmpty()) {
            syncService?.refreshNetworkAddresses()
            toast("No Wi-Fi or Hotspot IP found yet")
            return
        }
        val labels = latestAddresses.map { opt ->
            val kind = if (opt.isHotspotLikely) "Hotspot" else "Wi-Fi / LAN"
            "${opt.ip} ($kind • ${opt.interfaceName})"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose network IP for QR code")
            .setItems(labels) { _, which ->
                val chosen = latestAddresses[which]
                syncService?.selectHostIp(chosen.ip)
                toast("QR updated to ${chosen.ip}")
            }
            .setNegativeButton("Refresh") { _, _ ->
                syncService?.refreshNetworkAddresses()
            }
            .show()
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun formatDelay(ms: Int): String = if (ms > 0) "+$ms ms" else "$ms ms"

    private fun parseDelayText(text: String): Int {
        return text.replace("ms", "").replace("+", "").trim().toIntOrNull() ?: 0
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
