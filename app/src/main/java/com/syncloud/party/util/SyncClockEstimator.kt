package com.syncloud.party.util

import java.util.ArrayDeque
import kotlin.math.abs

/**
 * Cristian / NTP-style monotonic clock offset estimator.
 *
 * Keeps a sliding window of recent round-trip samples and estimates the
 * host-minus-local offset from the lowest-RTT subset to filter out Wi-Fi
 * queuing spikes and asymmetric delays.
 */
class SyncClockEstimator(
    private val maxSamples: Int = 24,
    private val maxAcceptableRttMs: Double = 1500.0
) {
    data class Sample(
        val rttMs: Double,
        val offsetMs: Double,
        val localRecvMs: Double
    )

    private val samples = ArrayDeque<Sample>()

    @Volatile
    var offsetMs: Double = 0.0
        private set

    @Volatile
    var bestRttMs: Double = Double.POSITIVE_INFINITY
        private set

    @Volatile
    var sampleCount: Int = 0
        private set

    @Synchronized
    fun reset() {
        samples.clear()
        offsetMs = 0.0
        bestRttMs = Double.POSITIVE_INFINITY
        sampleCount = 0
    }

    /**
     * Records one ping/pong exchange.
     *
     * @param clientSendMs local monotonic ms when ping was sent (t0)
     * @param hostRxMs host monotonic ms when ping arrived (t1)
     * @param hostTxMs host monotonic ms when pong departed (t2)
     * @param clientRecvMs local monotonic ms when pong arrived (t3)
     * @return true if the sample was accepted
     */
    @Synchronized
    fun addSample(
        clientSendMs: Double,
        hostRxMs: Double,
        hostTxMs: Double,
        clientRecvMs: Double
    ): Boolean {
        val rawRtt = (clientRecvMs - clientSendMs) - (hostTxMs - hostRxMs)
        if (!rawRtt.isFinite() || rawRtt < 0.0 || rawRtt > maxAcceptableRttMs) {
            return false
        }

        val sampleOffset = ((hostRxMs - clientSendMs) + (hostTxMs - clientRecvMs)) / 2.0
        if (!sampleOffset.isFinite()) return false

        samples.addLast(Sample(rawRtt, sampleOffset, clientRecvMs))
        while (samples.size > maxSamples) {
            samples.removeFirst()
        }

        val sortedByRtt = samples.sortedBy { it.rttMs }
        bestRttMs = sortedByRtt.first().rttMs
        sampleCount = sortedByRtt.size

        // Use the lowest-RTT third (at least 1, up to 6 samples) and take the median offset.
        val keepCount = (sortedByRtt.size / 3).coerceIn(1, 6)
        val bestOffsets = sortedByRtt.take(keepCount).map { it.offsetMs }.sorted()
        val candidateOffset = median(bestOffsets)

        // Blend gently after warm-up to prevent micro-jumps during playback; snap on big shifts.
        offsetMs = if (sampleCount <= 4 || abs(candidateOffset - offsetMs) > 25.0) {
            candidateOffset
        } else {
            offsetMs * 0.65 + candidateOffset * 0.35
        }
        return true
    }

    fun hostNowMs(localNowMs: Double): Double = localNowMs + offsetMs

    fun hostToLocalMs(hostTargetMs: Double): Double = hostTargetMs - offsetMs

    private fun median(sorted: List<Double>): Double {
        if (sorted.isEmpty()) return 0.0
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[mid - 1] + sorted[mid]) / 2.0
        } else {
            sorted[mid]
        }
    }
}
