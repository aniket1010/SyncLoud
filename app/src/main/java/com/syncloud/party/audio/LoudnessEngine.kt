package com.syncloud.party.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import com.syncloud.party.util.SoundMode

/**
 * Wraps Android's native LoudnessEnhancer (API 19+, universal across Android 5.0+)
 * and DynamicsProcessing limiter (API 28+, Android 9+) with graceful fallback
 * if a vendor ROM rejects hardware/software audio effects.
 */
class LoudnessEngine {
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var attachedSessionId: Int = -1

    @Synchronized
    fun attach(sessionId: Int) {
        if (sessionId <= 0 || sessionId == attachedSessionId) return
        release()
        attachedSessionId = sessionId

        try {
            loudnessEnhancer = LoudnessEnhancer(sessionId).apply {
                enabled = true
            }
        } catch (_: Throwable) {
            loudnessEnhancer = null
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val config = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2,
                    false, 0,
                    false, 0,
                    false, 0,
                    true
                ).build()

                val dp = DynamicsProcessing(0, sessionId, config)
                val limiter = DynamicsProcessing.Limiter(
                    true,
                    true,
                    0,
                    2.0f,   // attack ms
                    65.0f,  // release ms
                    10.0f,  // ratio
                    -1.8f,  // threshold dB
                    0.0f    // postGain dB
                )
                dp.setLimiterAllChannelsTo(limiter)
                dp.enabled = true
                dynamicsProcessing = dp
            } catch (_: Throwable) {
                dynamicsProcessing = null
            }
        }
    }

    @Synchronized
    fun applySettings(boostDb: Float, mode: SoundMode, muted: Boolean) {
        // Native LoudnessEnhancer handles the upper portion of the boost (paired with DSP limiter).
        val nativeDb = if (muted) 0f else (boostDb * 0.65f).coerceIn(0f, 10.5f)
        try {
            loudnessEnhancer?.let { le ->
                le.setTargetGain((nativeDb * 100f).toInt())
                le.enabled = !muted && nativeDb > 0.1f
            }
        } catch (_: Throwable) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                dynamicsProcessing?.let { dp ->
                    dp.enabled = !muted
                    val inputGainDb = when {
                        muted -> 0f
                        mode == SoundMode.PARTY_PUNCH -> (boostDb * 0.12f).coerceIn(0f, 2.0f)
                        mode == SoundMode.VOCAL_CLEAR -> (boostDb * 0.15f).coerceIn(0f, 2.4f)
                        else -> 0f
                    }
                    dp.setInputGainAllChannelsTo(inputGainDb)
                }
            } catch (_: Throwable) {
            }
        }
    }

    @Synchronized
    fun release() {
        try {
            loudnessEnhancer?.release()
        } catch (_: Throwable) {
        }
        loudnessEnhancer = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                dynamicsProcessing?.release()
            } catch (_: Throwable) {
            }
        }
        dynamicsProcessing = null
        attachedSessionId = -1
    }

    companion object {
        fun isBluetoothOutputActive(context: Context): Boolean {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            (it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET))
                }
            } else {
                @Suppress("DEPRECATION")
                am.isBluetoothA2dpOn || am.isBluetoothScoOn
            }
        }

        fun setMaxMediaVolume(context: Context): Int {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 100
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
            } catch (_: SecurityException) {
                // DND policies can restrict silent programmatic changes
            }
            return 100
        }

        fun getMediaVolumePercent(context: Context): Int {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            return ((cur * 100f) / max).toInt().coerceIn(0, 100)
        }
    }
}
