package com.syncloud.party.util

enum class AppRole {
    NONE,
    HOST,
    SPEAKER
}

enum class SoundMode(val id: String, val label: String) {
    PARTY_PUNCH("party", "Party Punch"),
    VOCAL_CLEAR("clear", "Loud & Clear"),
    FLAT_BOOST("flat", "Flat Boost");

    companion object {
        fun fromId(id: String?): SoundMode = entries.firstOrNull { it.id == id } ?: PARTY_PUNCH
    }
}

data class TrackInfo(
    val id: String,
    val title: String,
    val mimeType: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val filePath: String,
    val sampleRate: Int = 44100,
    val channelCount: Int = 2,
    val isDemo: Boolean = false
)

data class PlaybackState(
    val trackId: String = "",
    val trackTitle: String = "No track loaded",
    val mimeType: String = "audio/wav",
    val durationMs: Long = 0L,
    val sizeBytes: Long = 0L,
    val isPlaying: Boolean = false,
    val playAtHostMs: Double = 0.0,
    val positionAtStartMs: Long = 0L,
    val loop: Boolean = true,
    val syncPulseActive: Boolean = false,
    val syncPulseStartHostMs: Double = 0.0,
    val hostBoostDb: Float = 6.0f,
    val hostSpeakerProtect: Boolean = true,
    val hostSoundMode: SoundMode = SoundMode.PARTY_PUNCH
)

data class SpeakerPeer(
    val id: String,
    val name: String,
    val kind: String, // "APP" or "WEB"
    val status: String, // "buffering", "ready", "playing", "muted"
    val progressPct: Int = 0,
    val rttMs: Double = 0.0,
    val offsetMs: Double = 0.0,
    val delayAdjustMs: Int = 0,
    val muted: Boolean = false,
    val isHost: Boolean = false
)

data class DiscoveredRoom(
    val roomCode: String,
    val hostName: String,
    val hostIp: String,
    val port: Int,
    val trackTitle: String,
    val peerCount: Int,
    val lastSeenMs: Long
)

data class NetworkAddressOption(
    val interfaceName: String,
    val ip: String,
    val priority: Int,
    val isHotspotLikely: Boolean
)
