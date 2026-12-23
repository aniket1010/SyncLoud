package com.syncloud.party

import com.syncloud.party.util.SyncClockEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncClockEstimatorTest {

    @Test
    fun convergesToTrueOffsetAndRejectsSpikes() {
        val est = SyncClockEstimator()
        val trueOffset = 5000.0 // host is 5000 ms ahead of local

        // 6 clean low-RTT exchanges (4 ms RTT)
        repeat(6) { i ->
            val t0 = 1000.0 + i * 100.0
            val t1 = t0 + trueOffset + 2.0
            val t2 = t1 + 0.5
            val t3 = t0 + 4.5
            assertTrue(est.addSample(t0, t1, t2, t3))
        }

        // Inject noisy asymmetric Wi-Fi spike (180 ms RTT skewed by +120 ms)
        assertTrue(est.addSample(2000.0, 2000.0 + trueOffset + 160.0, 2000.0 + trueOffset + 161.0, 2181.0))

        assertEquals(trueOffset, est.offsetMs, 1.5)
        assertEquals(4.0, est.bestRttMs, 0.2)
        assertEquals(5000.0, est.hostToLocalMs(10000.0), 1.5)
    }

    @Test
    fun rejectsAbsurdAndNegativeRtt() {
        val est = SyncClockEstimator()
        assertFalse(est.addSample(100.0, 200.0, 250.0, 120.0)) // negative RTT
        assertFalse(est.addSample(100.0, 100.0, 100.0, 2500.0)) // > 1500 ms
        assertEquals(0, est.sampleCount)
    }
}
