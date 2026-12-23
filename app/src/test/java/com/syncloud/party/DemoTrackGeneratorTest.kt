package com.syncloud.party

import com.syncloud.party.audio.DemoTrackGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

class DemoTrackGeneratorTest {

    @Test
    fun generatesValidLoudStereoWav() {
        val tmp = File.createTempFile("syncloud_test_beat", ".wav")
        try {
            val durationMs = DemoTrackGenerator.generateWavFile(tmp)
            assertTrue("Expected ~15.48s beat, got $durationMs", durationMs in 15000..16000)

            val bytes = tmp.readBytes()
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
            val bb = ByteBuffer.wrap(bytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(DemoTrackGenerator.CHANNELS.toShort(), bb.getShort(22))
            assertEquals(DemoTrackGenerator.SAMPLE_RATE, bb.getInt(24))
            assertEquals(16.toShort(), bb.getShort(34))

            val pcm = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var peak = 0
            var sumSq = 0.0
            val count = pcm.remaining()
            for (i in 0 until count) {
                val s = pcm.get(i).toInt()
                if (abs(s) > peak) peak = abs(s)
                sumSq += (s / 32768.0) * (s / 32768.0)
            }
            val rms = sqrt(sumSq / count)
            assertTrue("Peak should be loud near -0.8 dBFS, got $peak", peak in 25000..32000)
            assertTrue("RMS should be energetic, got $rms", rms > 0.12)
        } finally {
            tmp.delete()
        }
    }
}
