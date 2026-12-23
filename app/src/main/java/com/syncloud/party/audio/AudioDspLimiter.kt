package com.syncloud.party.audio

import com.syncloud.party.util.SoundMode
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Zero-allocation in-place 16-bit PCM processor providing:
 * - Pre-gain loudness boost (dB -> linear)
 * - Optional 140 Hz 1-pole high-pass filter to reduce tiny phone speaker rattle/distortion
 * - Sound mode shaping (Party Punch / Loud & Clear / Flat Boost)
 * - Smooth tanh soft-limiter guaranteeing zero harsh digital wrap-around clipping
 * - RMS level measurement for real-time audio meters
 */
class AudioDspLimiter(
    private var sampleRate: Int = 44100,
    private var channels: Int = 2
) {
    private var hpfAlpha = 0.98f
    private var hpfPrevIn = FloatArray(2)
    private var hpfPrevOut = FloatArray(2)
    private var lowLpState = FloatArray(2)
    private var midLpState = FloatArray(2)
    private var lowAlpha = 0.05f
    private var midAlpha = 0.25f

    init {
        configure(sampleRate, channels)
    }

    fun configure(sampleRate: Int, channels: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8000)
        this.channels = channels.coerceIn(1, 2)
        // 140 Hz high-pass coefficient: RC / (RC + dt)
        val dt = 1.0f / this.sampleRate
        val rcHpf = 1.0f / (2.0f * PI.toFloat() * 140.0f)
        hpfAlpha = rcHpf / (rcHpf + dt)

        // Low (~350 Hz) and Presence split (~2200 Hz) for lightweight tone shaping
        lowAlpha = (1.0 - exp(-2.0 * PI * 350.0 / this.sampleRate)).toFloat()
        midAlpha = (1.0 - exp(-2.0 * PI * 2200.0 / this.sampleRate)).toFloat()
        reset()
    }

    fun reset() {
        hpfPrevIn.fill(0f)
        hpfPrevOut.fill(0f)
        lowLpState.fill(0f)
        midLpState.fill(0f)
    }

    /**
     * Processes PCM 16-bit interleaved samples in place and returns normalized RMS level [0..1].
     */
    fun process(
        samples: ShortArray,
        count: Int,
        boostDb: Float,
        speakerProtect: Boolean,
        mode: SoundMode,
        muted: Boolean
    ): Float {
        if (count <= 0) return 0f
        if (muted) {
            samples.fill(0, 0, count)
            return 0f
        }

        // Software DSP handles gentle pre-boost + limiting (paired with native LoudnessEnhancer).
        val softwareDb = (boostDb * 0.45f).coerceIn(0f, 8.5f)
        val gain = 10.0.pow(softwareDb / 20.0).toFloat()
        val chCount = channels
        var sumSq = 0.0

        val knee = 0.72f
        val invRange = 1.0f - knee

        var i = 0
        while (i < count) {
            val ch = i % chCount
            var x = samples[i].toFloat() / 32768.0f

            if (speakerProtect) {
                val hp = hpfAlpha * (hpfPrevOut[ch] + x - hpfPrevIn[ch])
                hpfPrevIn[ch] = x
                hpfPrevOut[ch] = hp
                x = hp
            }

            if (mode != SoundMode.FLAT_BOOST) {
                lowLpState[ch] += lowAlpha * (x - lowLpState[ch])
                midLpState[ch] += midAlpha * (x - midLpState[ch])
                val lowBand = lowLpState[ch]
                val midBand = midLpState[ch] - lowBand
                val highBand = x - midLpState[ch]
                x = when (mode) {
                    SoundMode.PARTY_PUNCH -> lowBand * 1.16f + midBand * 1.02f + highBand * 1.24f
                    SoundMode.VOCAL_CLEAR -> lowBand * 0.88f + midBand * 1.32f + highBand * 1.18f
                    SoundMode.FLAT_BOOST -> x
                }
            }

            var y = x * gain
            // Soft-knee saturation prevents harsh clipping while pushing perceived loudness
            val mag = abs(y)
            if (mag > knee) {
                val excess = (mag - knee) / invRange
                val limited = knee + invRange * tanh(excess.toDouble()).toFloat()
                y = if (y >= 0f) limited else -limited
            }
            if (y > 0.999f) y = 0.999f
            else if (y < -0.999f) y = -0.999f

            samples[i] = (y * 32767.0f).toInt().coerceIn(-32768, 32767).toShort()
            sumSq += (y * y).toDouble()
            i++
        }

        val rms = sqrt(sumSq / count.toDouble()).toFloat()
        return (rms * 2.2f).coerceIn(0f, 1f)
    }
}
