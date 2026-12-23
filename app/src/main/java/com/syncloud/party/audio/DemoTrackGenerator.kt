package com.syncloud.party.audio

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

/**
 * Generates an energetic, clean, loopable 124 BPM stereo WAV party demo beat
 * so users can immediately test multi-phone sync and loudness without picking a file.
 */
object DemoTrackGenerator {
    const val SAMPLE_RATE = 44100
    const val CHANNELS = 2
    const val BPM = 124.0
    const val BARS = 8
    const val BEATS_PER_BAR = 4
    const val TOTAL_BEATS = BARS * BEATS_PER_BAR

    fun generateWavFile(outFile: File): Long {
        val beatSec = 60.0 / BPM
        val durationSec = TOTAL_BEATS * beatSec
        val totalFrames = (durationSec * SAMPLE_RATE).toInt()
        val dataBytes = totalFrames * CHANNELS * 2

        val left = DoubleArray(totalFrames)
        val right = DoubleArray(totalFrames)
        val rng = Random(42)

        // Chord roots (Am - F - C - G repeated twice) in MIDI notes
        val roots = intArrayOf(45, 41, 48, 43, 45, 41, 48, 43)
        val chordIntervals = arrayOf(
            intArrayOf(0, 3, 7, 12),   // Am
            intArrayOf(0, 4, 7, 12),   // F
            intArrayOf(0, 4, 7, 12),   // C
            intArrayOf(0, 4, 7, 12)    // G
        )

        val beatFrames = (beatSec * SAMPLE_RATE).toInt()

        for (beat in 0 until TOTAL_BEATS) {
            val start = beat * beatFrames
            val bar = beat / BEATS_PER_BAR
            val beatInBar = beat % BEATS_PER_BAR
            val rootMidi = roots[bar]

            // 1. Punchy kick drum on every beat (sharp transient helps hear sync accuracy!)
            val kickLen = (0.28 * SAMPLE_RATE).toInt()
            var kickPhase = 0.0
            for (i in 0 until kickLen) {
                val idx = start + i
                if (idx >= totalFrames) break
                val t = i.toDouble() / SAMPLE_RATE
                val freq = 48.0 + 135.0 * exp(-t * 28.0)
                kickPhase += 2.0 * PI * freq / SAMPLE_RATE
                val env = exp(-t * 9.2)
                val click = exp(-t * 140.0) * 0.48
                val sample = (sin(kickPhase) * env * 0.85 + click)
                left[idx] += sample
                right[idx] += sample
            }

            // 2. Crisp clap/snare on beats 2 and 4
            if (beatInBar == 1 || beatInBar == 3) {
                val clapLen = (0.19 * SAMPLE_RATE).toInt()
                for (i in 0 until clapLen) {
                    val idx = start + i
                    if (idx >= totalFrames) break
                    val t = i.toDouble() / SAMPLE_RATE
                    val noise = (rng.nextDouble() * 2.0 - 1.0)
                    val env = exp(-t * 22.0) * (1.0 + 0.5 * exp(-abs(t - 0.012) * 350.0))
                    val tone = sin(2.0 * PI * 210.0 * t) * exp(-t * 38.0) * 0.25
                    val s = noise * env * 0.42 + tone
                    left[idx] += s * 0.96
                    right[idx] += s * 1.04
                }
            }

            // 3. Offbeat crisp hi-hat (audible on even tiny phone speakers)
            val hatStart = start + beatFrames / 2
            val hatLen = (0.09 * SAMPLE_RATE).toInt()
            var prevNoise = 0.0
            for (i in 0 until hatLen) {
                val idx = hatStart + i
                if (idx >= totalFrames) break
                val t = i.toDouble() / SAMPLE_RATE
                val n = rng.nextDouble() * 2.0 - 1.0
                val hp = n - prevNoise * 0.85
                prevNoise = n
                val s = hp * exp(-t * 42.0) * 0.26
                left[idx] += s * 0.88
                right[idx] += s * 1.12
            }

            // 4. Driving offbeat synth bassline (warm upper harmonics for small speakers)
            val bassFreq = midiToFreq(rootMidi - 12)
            val bassFreqHigh = midiToFreq(rootMidi)
            val bassLen = (beatSec * 0.44 * SAMPLE_RATE).toInt()
            for (sub in intArrayOf(beatFrames / 2)) {
                val bStart = start + sub
                for (i in 0 until bassLen) {
                    val idx = bStart + i
                    if (idx >= totalFrames) break
                    val t = i.toDouble() / SAMPLE_RATE
                    val env = exp(-t * 6.5) * (1.0 - exp(-t * 220.0))
                    val subWave = sin(2.0 * PI * bassFreq * t) * 0.55
                    val upperWave = (sin(2.0 * PI * bassFreqHigh * t) +
                        0.4 * sin(4.0 * PI * bassFreqHigh * t)) * 0.35
                    val s = (subWave + upperWave) * env * 0.42
                    left[idx] += s
                    right[idx] += s
                }
            }

            // 5. Bright chord stab + arpeggio accent (projects clearly across phone speakers)
            val chord = chordIntervals[bar % chordIntervals.size]
            val stabSteps = if (beatInBar == 0 || beatInBar == 2) {
                intArrayOf(0, (beatFrames * 0.75).toInt())
            } else {
                intArrayOf(beatFrames / 2)
            }
            for ((sIdx, offset) in stabSteps.withIndex()) {
                val cStart = start + offset
                val cLen = (0.17 * SAMPLE_RATE).toInt()
                for (i in 0 until cLen) {
                    val idx = cStart + i
                    if (idx >= totalFrames) break
                    val t = i.toDouble() / SAMPLE_RATE
                    val env = exp(-t * 14.0) * (1.0 - exp(-t * 320.0))
                    var sumL = 0.0
                    var sumR = 0.0
                    for ((noteIdx, interval) in chord.withIndex()) {
                        val octaveShift = if (sIdx == 1 && noteIdx == 3) 24 else 12
                        val f = midiToFreq(rootMidi + interval + octaveShift)
                        val wave = sin(2.0 * PI * f * t) + 0.28 * sin(4.0 * PI * f * t)
                        val pan = if (noteIdx % 2 == 0) 0.78 else 1.12
                        sumL += wave * pan
                        sumR += wave * (1.9 - pan)
                    }
                    left[idx] += (sumL / chord.size) * env * 0.26
                    right[idx] += (sumR / chord.size) * env * 0.26
                }
            }
        }

        // Gentle master limiter & normalization to ~ -0.8 dBFS for loud, punchy playback
        val peakTarget = 0.91
        var maxSample = 0.001
        for (i in 0 until totalFrames) {
            left[i] = tanh(left[i] * 1.15)
            right[i] = tanh(right[i] * 1.15)
            maxSample = maxOf(maxSample, abs(left[i]), abs(right[i]))
        }
        val norm = peakTarget / maxSample

        outFile.parentFile?.mkdirs()
        FileOutputStream(outFile).use { fos ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(36 + dataBytes)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16) // PCM chunk size
            header.putShort(1) // AudioFormat PCM
            header.putShort(CHANNELS.toShort())
            header.putInt(SAMPLE_RATE)
            header.putInt(SAMPLE_RATE * CHANNELS * 2) // byteRate
            header.putShort((CHANNELS * 2).toShort()) // blockAlign
            header.putShort(16) // bitsPerSample
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataBytes)
            fos.write(header.array())

            val pcmBuf = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until totalFrames) {
                if (pcmBuf.remaining() < 4) {
                    fos.write(pcmBuf.array(), 0, pcmBuf.position())
                    pcmBuf.clear()
                }
                val l = (left[i] * norm * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                val r = (right[i] * norm * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                pcmBuf.putShort(l)
                pcmBuf.putShort(r)
            }
            if (pcmBuf.position() > 0) {
                fos.write(pcmBuf.array(), 0, pcmBuf.position())
            }
        }

        return (durationSec * 1000.0).toLong()
    }

    private fun midiToFreq(midi: Int): Double = 440.0 * 2.0.pow((midi - 69) / 12.0)
}
