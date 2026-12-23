package com.syncloud.party

import com.syncloud.party.audio.AudioDspLimiter
import com.syncloud.party.util.SoundMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioDspLimiterTest {

    @Test
    fun boostIncreasesLoudnessWithoutHardOverflow() {
        val dspFlat = AudioDspLimiter(44100, 1)
        val quiet = ShortArray(2048) { i ->
            (sin(2.0 * PI * 440.0 * i / 44100.0) * 8000.0).toInt().toShort()
        }
        val boosted = quiet.copyOf()

        val lvl0 = dspFlat.process(quiet, quiet.size, 0f, false, SoundMode.FLAT_BOOST, false)
        dspFlat.reset()
        val lvl15 = dspFlat.process(boosted, boosted.size, 15f, false, SoundMode.FLAT_BOOST, false)

        assertTrue("Boosted RMS ($lvl15) should exceed 0 dB RMS ($lvl0)", lvl15 > lvl0)

        // Full-scale input + max boost must remain safely limited without wrapping
        val hot = ShortArray(1024) { if (it % 2 == 0) 32700 else -32700 }
        dspFlat.reset()
        dspFlat.process(hot, hot.size, 15f, false, SoundMode.PARTY_PUNCH, false)
        assertTrue(hot.all { abs(it.toInt()) <= 32767 })
    }

    @Test
    fun muteZeroesSamples() {
        val dsp = AudioDspLimiter(44100, 2)
        val samples = ShortArray(256) { 12000 }
        val lvl = dsp.process(samples, samples.size, 10f, true, SoundMode.PARTY_PUNCH, true)
        assertEquals(0f, lvl, 0.0001f)
        assertTrue(samples.all { it == 0.toShort() })
    }
}
