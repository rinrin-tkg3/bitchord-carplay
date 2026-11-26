package com.music.bitchord.playback.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

class AcousticLatencyEngineTest {

    /**
     * Generates a synthetic musical signal with realistic percussive & melodic onsets
     * across 300–3500 Hz at 16 kHz, feeds it into [AcousticLatencyEngine.ReferenceRingBuffer]
     * as 48 kHz stereo [AudioBlock]s, delays it by +480 ms with cabin noise for the mic,
     * and verifies [AcousticLatencyEngine.estimateLag] locks onto ~480 ms within ±20 ms.
     */
    @Test
    fun estimatesSyntheticBluetoothAcousticLagWithin20Ms() {
        val refRate = 48_000
        val micRate = AcousticLatencyEngine.SAMPLE_RATE_HZ
        val trueLagMs = 480
        val totalDurationSec = 7.0
        val totalRefSamples = (refRate * totalDurationSec).toInt()

        // Generate musical burst events at irregular beat timings so autocorrelation has a single sharp peak
        val rng = Random(42)
        val onsetTimesSec = doubleArrayOf(
            0.35, 0.72, 1.18, 1.55, 2.04, 2.41, 2.79, 3.22,
            3.68, 4.05, 4.51, 4.92, 5.38, 5.79, 6.24, 6.61,
        )
        val onsetFreqs = doubleArrayOf(
            440.0, 880.0, 620.0, 1320.0, 520.0, 1760.0, 740.0, 2200.0,
            490.0, 1180.0, 660.0, 2600.0, 580.0, 1540.0, 820.0, 1980.0,
        )

        fun signalAt(tSec: Double): Float {
            var sum = 0.0
            for (k in onsetTimesSec.indices) {
                val dt = tSec - onsetTimesSec[k]
                if (dt >= 0.0 && dt < 0.22) {
                    val env = exp(-dt * 18.0) * (1.0 - exp(-dt * 240.0))
                    val f = onsetFreqs[k]
                    sum += env * (
                        0.6 * sin(2.0 * PI * f * dt) +
                            0.3 * sin(2.0 * PI * (f * 1.5) * dt) +
                            0.15 * sin(2.0 * PI * (f * 2.1) * dt)
                        )
                }
            }
            return sum.toFloat().coerceIn(-1f, 1f)
        }

        val ring = AcousticLatencyEngine.ReferenceRingBuffer(capacityFrames = 500)
        val blockFrames = 1024
        val block = AudioBlock(channelCount = 2, capacityFrames = blockFrames)
        val startNanos = 10_000_000_000L

        var sampleCursor = 0
        while (sampleCursor < totalRefSamples) {
            val n = minOf(blockFrames, totalRefSamples - sampleCursor)
            block.reset(n)
            for (i in 0 until n) {
                val t = (sampleCursor + i).toDouble() / refRate.toDouble()
                val v = signalAt(t)
                block.samples[i * 2] = v
                block.samples[i * 2 + 1] = v
            }
            sampleCursor += n
            val blockEndNanos = startNanos + (sampleCursor.toLong() * 1_000_000_000L) / refRate
            ring.pushAudioBlock(block, refRate, blockEndNanos)
        }

        // Mic listens from t = 2.5s .. 6.0s (3.5s window), hearing reference delayed by trueLagMs + cabin noise
        val micStartSec = 2.5
        val micDurSec = 3.5
        val micCount = (micDurSec * micRate).toInt()
        val micSamples = FloatArray(micCount)
        val lagSec = trueLagMs / 1000.0
        for (i in 0 until micCount) {
            val wallT = micStartSec + (i.toDouble() / micRate.toDouble())
            val delayedSig = signalAt(wallT - lagSec) * 0.65f
            val noise = (rng.nextFloat() * 2f - 1f) * 0.04f
            micSamples[i] = (delayedSig + noise).coerceIn(-1f, 1f)
        }
        val micEndNanos = startNanos + ((micStartSec + micDurSec) * 1_000_000_000.0).toLong()

        val refFrames = ring.snapshot()
        val micFrames = AcousticLatencyEngine.extractFramesFromMono16k(micSamples, micCount, micEndNanos)
        val estimate = AcousticLatencyEngine.estimateLag(refFrames, micFrames, minLagMs = -100, maxLagMs = 3_000)

        assertNotNull("Expected non-null lag estimate", estimate)
        assertTrue(
            "Expected confident lock but got lag=${estimate!!.lagMs}ms corr=${estimate.peakCorrelation} psr=${estimate.psr}",
            estimate.confident,
        )
        assertTrue(
            "Expected lag within ±20ms of $trueLagMs ms, got ${estimate.lagMs} ms",
            abs(estimate.lagMs - trueLagMs) <= 20,
        )
    }

    @Test
    fun rejectsUncorrelatedNoiseWithoutFalsePositiveLock() {
        val refRate = 48_000
        val micRate = AcousticLatencyEngine.SAMPLE_RATE_HZ
        val rng = Random(99)
        val ring = AcousticLatencyEngine.ReferenceRingBuffer(capacityFrames = 500)
        val block = AudioBlock(channelCount = 2, capacityFrames = 1024)
        val startNanos = 20_000_000_000L

        var cursor = 0
        val totalRef = refRate * 6
        while (cursor < totalRef) {
            val n = minOf(1024, totalRef - cursor)
            block.reset(n)
            for (i in 0 until n) {
                val t = (cursor + i).toDouble() / refRate
                val pulse = if (((t * 2.0).toInt() % 2) == 0) sin(2.0 * PI * 700.0 * t).toFloat() * 0.5f else 0f
                block.samples[i * 2] = pulse
                block.samples[i * 2 + 1] = pulse
            }
            cursor += n
            ring.pushAudioBlock(block, refRate, startNanos + (cursor.toLong() * 1_000_000_000L) / refRate)
        }

        // Pure uncorrelated noise in mic
        val micCount = micRate * 3
        val micNoise = FloatArray(micCount) { (rng.nextFloat() * 2f - 1f) * 0.2f }
        val micEndNanos = startNanos + 5_500_000_000L

        val estimate = AcousticLatencyEngine.estimateLag(
            refFrames = ring.snapshot(),
            micFrames = AcousticLatencyEngine.extractFramesFromMono16k(micNoise, micCount, micEndNanos),
        )
        assertFalse(
            "Uncorrelated cabin noise must NOT produce a confident lag lock (got $estimate)",
            estimate?.confident == true,
        )
    }
}
