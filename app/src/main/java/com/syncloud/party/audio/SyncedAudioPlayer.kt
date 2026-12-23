package com.syncloud.party.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.syncloud.party.util.PlaybackState
import com.syncloud.party.util.SoundMode
import com.syncloud.party.util.TrackInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.sin

/**
 * Sample-accurate synchronized PCM audio player.
 *
 * Uses MediaExtractor + MediaCodec (or raw PCM passthrough for WAV) feeding an AudioTrack
 * paired with LoudnessEngine and AudioDspLimiter. Continuously tracks host clock offset
 * to stay phase-locked across multiple Android devices.
 */
class SyncedAudioPlayer(
    private val hostNowProvider: () -> Double,
    private val hostToLocalProvider: (Double) -> Double,
    private val onLevelUpdate: (Float) -> Unit,
    private val onPositionUpdate: (Long) -> Unit,
    private val onPulseTick: () -> Unit,
    private val onTrackEnded: () -> Unit
) {
    private val generation = AtomicInteger(0)
    private var workerThread: Thread? = null
    private val loudnessEngine = LoudnessEngine()

    @Volatile
    var boostDb: Float = 6.0f

    @Volatile
    var speakerProtect: Boolean = true

    @Volatile
    var soundMode: SoundMode = SoundMode.PARTY_PUNCH

    @Volatile
    var muted: Boolean = false

    @Volatile
    var delayAdjustMs: Int = 0

    @Volatile
    var currentDriftMs: Double = 0.0
        private set

    @Volatile
    private var activeTrack: AudioTrack? = null

    fun updateAudioParams(
        boostDb: Float,
        speakerProtect: Boolean,
        mode: SoundMode,
        muted: Boolean,
        delayAdjustMs: Int
    ) {
        this.boostDb = boostDb.coerceIn(0f, 15f)
        this.speakerProtect = speakerProtect
        this.soundMode = mode
        this.muted = muted
        this.delayAdjustMs = delayAdjustMs.coerceIn(-250, 250)
        loudnessEngine.applySettings(this.boostDb, this.soundMode, this.muted)
    }

    fun startPlayback(track: TrackInfo, state: PlaybackState) {
        stop()
        val gen = generation.incrementAndGet()
        workerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                if (state.syncPulseActive) {
                    runSyncPulseLoop(gen, state.syncPulseStartHostMs)
                } else if (state.isPlaying) {
                    runMediaLoop(gen, track, state)
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
            } finally {
                if (generation.get() == gen) {
                    onLevelUpdate(0f)
                }
            }
        }, "SyncLoud-Audio").apply { start() }
    }

    fun startSyncPulse(pulseStartHostMs: Double) {
        stop()
        val gen = generation.incrementAndGet()
        workerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                runSyncPulseLoop(gen, pulseStartHostMs)
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
            } finally {
                if (generation.get() == gen) {
                    onLevelUpdate(0f)
                }
            }
        }, "SyncLoud-Pulse").apply { start() }
    }

    fun stop() {
        generation.incrementAndGet()
        val t = workerThread
        workerThread = null
        try {
            activeTrack?.pause()
            activeTrack?.flush()
        } catch (_: Throwable) {
        }
        t?.interrupt()
        try {
            t?.join(250)
        } catch (_: InterruptedException) {
        }
        releaseTrack()
        onLevelUpdate(0f)
        currentDriftMs = 0.0
    }

    fun release() {
        stop()
        loudnessEngine.release()
    }

    private fun releaseTrack() {
        loudnessEngine.release()
        try {
            activeTrack?.stop()
        } catch (_: Throwable) {
        }
        try {
            activeTrack?.release()
        } catch (_: Throwable) {
        }
        activeTrack = null
    }

    private fun createAudioTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val channelMask = if (channels <= 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val bufBytes = (minBuf * 2).coerceAtLeast(sampleRate * channels * 2 / 12)

        val track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            AudioTrack(attrs, fmt, bufBytes, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                AudioManager.STREAM_MUSIC,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes,
                AudioTrack.MODE_STREAM
            )
        }

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return null
        }

        activeTrack = track
        loudnessEngine.attach(track.audioSessionId)
        loudnessEngine.applySettings(boostDb, soundMode, muted)
        return track
    }

    private fun runSyncPulseLoop(gen: Int, pulseStartHostMs: Double) {
        val sr = 44100
        val ch = 2
        val track = createAudioTrack(sr, ch) ?: return
        val dsp = AudioDspLimiter(sr, ch)
        val pulseFrames = (0.095 * sr).toInt()
        val basePulse = ShortArray(pulseFrames * ch)
        for (i in 0 until pulseFrames) {
            val t = i.toDouble() / sr
            val env = exp(-t * 36.0)
            val tone = sin(2.0 * PI * 1480.0 * t) * 0.72 + sin(2.0 * PI * 2960.0 * t) * 0.25
            val click = if (i < 160) (1.0 - i / 160.0) * 0.65 else 0.0
            val s = ((tone * env + click) * 26000.0).toInt().coerceIn(-32768, 32767).toShort()
            basePulse[i * ch] = s
            basePulse[i * ch + 1] = s
        }
        val silenceChunk = ShortArray(2048 * ch)
        track.play()

        var nextIndex = maxOf(
            0L,
            ceil((hostNowProvider() - pulseStartHostMs) / 1000.0).toLong()
        )
        val workBuf = ShortArray(basePulse.size)

        while (generation.get() == gen && !Thread.currentThread().isInterrupted) {
            val targetHostMs = pulseStartHostMs + nextIndex * 1000.0
            val targetLocalMs = hostToLocalProvider(targetHostMs) + delayAdjustMs
            var remainingMs = targetLocalMs - localNowMs()
            while (remainingMs > 18.0 && generation.get() == gen && !Thread.currentThread().isInterrupted) {
                // Keep AudioTrack warm with silence so hardware doesn't sleep
                track.write(silenceChunk, 0, minOf(silenceChunk.size, 512 * ch))
                val sleepMs = (remainingMs - 14.0).toLong().coerceIn(4L, 40L)
                Thread.sleep(sleepMs)
                remainingMs = (hostToLocalProvider(targetHostMs) + delayAdjustMs) - localNowMs()
            }
            if (generation.get() != gen) break

            if (remainingMs > 0.5) {
                val padFrames = ((remainingMs / 1000.0) * sr).toInt().coerceIn(0, sr / 2)
                if (padFrames > 0) {
                    val pad = ShortArray(padFrames * ch)
                    track.write(pad, 0, pad.size)
                }
            }

            System.arraycopy(basePulse, 0, workBuf, 0, basePulse.size)
            val lvl = dsp.process(workBuf, workBuf.size, boostDb, speakerProtect, soundMode, muted)
            track.write(workBuf, 0, workBuf.size)
            onPulseTick()
            onLevelUpdate(lvl)
            Thread.sleep(110L)
            onLevelUpdate(0f)
            nextIndex++
        }
        releaseTrack()
    }

    private fun runMediaLoop(gen: Int, trackInfo: TrackInfo, state: PlaybackState) {
        val file = File(trackInfo.filePath)
        if (!file.exists()) return

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var audioTrackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    format = f
                    break
                }
            }
            if (audioTrackIdx < 0 || format == null) return
            extractor.selectTrack(audioTrackIdx)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return
            val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                trackInfo.sampleRate.coerceAtLeast(8000)
            }
            val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            } else {
                trackInfo.channelCount.coerceIn(1, 2)
            }
            val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                (format.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(1L)
            } else {
                trackInfo.durationMs.coerceAtLeast(1L)
            }

            val isRawPcm = mime.equals("audio/raw", ignoreCase = true)
            if (!isRawPcm) {
                codec = MediaCodec.createDecoderByType(mime)
                codec.configure(format, null, null, 0)
                codec.start()
            }

            val audioTrack = createAudioTrack(sampleRate, channels) ?: return
            val dsp = AudioDspLimiter(sampleRate, channels)

            val targetLocalStart = hostToLocalProvider(state.playAtHostMs) + delayAdjustMs
            val nowLocal = localNowMs()
            var startPosMs = state.positionAtStartMs

            if (nowLocal > targetLocalStart) {
                val elapsed = (nowLocal - targetLocalStart).toLong()
                startPosMs = if (state.loop) {
                    (state.positionAtStartMs + elapsed) % durationMs
                } else {
                    state.positionAtStartMs + elapsed
                }
                if (!state.loop && startPosMs >= durationMs) {
                    onTrackEnded()
                    return
                }
            }

            if (startPosMs > 0L) {
                extractor.seekTo(startPosMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                codec?.flush()
            }

            // Wait accurately until scheduled local start timestamp
            if (targetLocalStart > localNowMs()) {
                var rem = targetLocalStart - localNowMs()
                while (rem > 14.0 && generation.get() == gen && !Thread.currentThread().isInterrupted) {
                    Thread.sleep((rem - 10.0).toLong().coerceIn(2L, 60L))
                    rem = (hostToLocalProvider(state.playAtHostMs) + delayAdjustMs) - localNowMs()
                }
                if (generation.get() != gen) return
                if (rem > 0.5) {
                    val padFrames = ((rem / 1000.0) * sampleRate).toInt().coerceIn(0, sampleRate / 4)
                    if (padFrames > 0) {
                        audioTrack.write(ShortArray(padFrames * channels), 0, padFrames * channels)
                    }
                }
            }

            audioTrack.play()
            var lastSpeed = 1.0f
            var lastUiUpdateMs = 0L
            var lastDriftCheckMs = 0L
            var scratchShorts = ShortArray(8192)
            val rawReadBuf = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)
            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var trimUntilUs = startPosMs * 1000L
            var currentPosUs: Long
            var outChannels = channels

            while (generation.get() == gen && !Thread.currentThread().isInterrupted) {
                val decodedCount: Int
                val chunkPtsUs: Long

                if (isRawPcm) {
                    val readBytes = extractor.readSampleData(rawReadBuf, 0)
                    if (readBytes < 0) {
                        if (state.loop) {
                            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            trimUntilUs = 0L
                            continue
                        } else {
                            onTrackEnded()
                            break
                        }
                    }
                    chunkPtsUs = extractor.sampleTime.coerceAtLeast(0L)
                    extractor.advance()
                    val sampleCount = readBytes / 2
                    if (scratchShorts.size < sampleCount) scratchShorts = ShortArray(sampleCount)
                    rawReadBuf.limit(readBytes)
                    rawReadBuf.position(0)
                    rawReadBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(scratchShorts, 0, sampleCount)
                    rawReadBuf.clear()
                    decodedCount = sampleCount
                } else {
                    val activeCodec = codec ?: break
                    if (!sawInputEos) {
                        val inIdx = activeCodec.dequeueInputBuffer(8000L)
                        if (inIdx >= 0) {
                            val inBuf = activeCodec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                val size = extractor.readSampleData(inBuf, 0)
                                if (size < 0) {
                                    activeCodec.queueInputBuffer(
                                        inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    sawInputEos = true
                                } else {
                                    activeCodec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIdx = activeCodec.dequeueOutputBuffer(bufferInfo, 8000L)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val outFmt = activeCodec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                            dsp.configure(sampleRate, outChannels)
                        }
                        continue
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        continue
                    } else if (outIdx < 0) {
                        continue
                    }

                    val outBuf = activeCodec.getOutputBuffer(outIdx)
                    val sampleCount = if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        val count = bufferInfo.size / 2
                        if (scratchShorts.size < count) scratchShorts = ShortArray(count)
                        outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(scratchShorts, 0, count)
                        count
                    } else {
                        0
                    }
                    chunkPtsUs = bufferInfo.presentationTimeUs.coerceAtLeast(0L)
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    activeCodec.releaseOutputBuffer(outIdx, false)

                    if (isEos) {
                        sawOutputEos = true
                        if (state.loop) {
                            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            activeCodec.flush()
                            sawInputEos = false
                            sawOutputEos = false
                            trimUntilUs = 0L
                        }
                    }
                    if (sampleCount == 0) {
                        if (sawOutputEos && !state.loop) {
                            onTrackEnded()
                            break
                        }
                        continue
                    }
                    decodedCount = sampleCount
                }

                // Trim samples prior to exact requested start timestamp
                if (trimUntilUs > 0L) {
                    val framesInChunk = decodedCount / outChannels
                    val chunkEndUs = chunkPtsUs + (framesInChunk * 1_000_000L) / sampleRate
                    if (chunkEndUs <= trimUntilUs) {
                        continue
                    }
                    trimUntilUs = 0L
                }

                currentPosUs = chunkPtsUs
                val rms = dsp.process(
                    scratchShorts,
                    decodedCount,
                    boostDb,
                    speakerProtect,
                    soundMode,
                    muted
                )
                audioTrack.write(scratchShorts, 0, decodedCount)

                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastUiUpdateMs >= 45L) {
                    lastUiUpdateMs = nowMs
                    onLevelUpdate(rms)
                    onPositionUpdate((currentPosUs / 1000L).coerceIn(0L, durationMs))
                }

                // Drift correction relative to the host's authoritative timeline
                if (nowMs - lastDriftCheckMs >= 260L) {
                    lastDriftCheckMs = nowMs
                    val expectedRaw = (hostNowProvider() - state.playAtHostMs - delayAdjustMs) +
                        state.positionAtStartMs
                    val expectedPosMs = if (state.loop) {
                        ((expectedRaw % durationMs) + durationMs) % durationMs
                    } else {
                        expectedRaw
                    }
                    val actualPosMs = currentPosUs / 1000.0
                    var drift = expectedPosMs - actualPosMs
                    if (state.loop) {
                        val half = durationMs / 2.0
                        if (drift > half) drift -= durationMs
                        else if (drift < -half) drift += durationMs
                    }
                    currentDriftMs = drift

                    if (abs(drift) > 75.0 && expectedPosMs >= 0.0 && expectedPosMs < durationMs) {
                        val seekMs = expectedPosMs.toLong().coerceIn(0L, durationMs - 1L)
                        extractor.seekTo(seekMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec?.flush()
                        sawInputEos = false
                        sawOutputEos = false
                        trimUntilUs = seekMs * 1000L
                        lastSpeed = setTrackSpeed(audioTrack, 1.0f, lastSpeed)
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        val targetSpeed = when {
                            abs(drift) < 7.0 -> 1.0f
                            drift > 0 -> (1.0f + (drift.toFloat() / 2200f)).coerceAtMost(1.018f)
                            else -> (1.0f + (drift.toFloat() / 2200f)).coerceAtLeast(0.982f)
                        }
                        lastSpeed = setTrackSpeed(audioTrack, targetSpeed, lastSpeed)
                    }
                }

                if (sawOutputEos && !state.loop) {
                    onTrackEnded()
                    break
                }
            }
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Throwable) {
            }
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
            releaseTrack()
        }
    }

    private fun setTrackSpeed(track: AudioTrack, target: Float, current: Float): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return 1.0f
        if (abs(target - current) < 0.002f) return current
        return try {
            val params = PlaybackParams().setSpeed(target)
            track.playbackParams = params
            target
        } catch (_: Throwable) {
            current
        }
    }

    companion object {
        fun localNowMs(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000.0
    }
}
