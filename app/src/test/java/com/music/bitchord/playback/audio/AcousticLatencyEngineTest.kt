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

    private fun runSyntheticLagScenario(trueLagMs: Int, totalDurationSec: Double, micStartSec: Double) {
        val refRate = 48_000
        val micRate = AcousticLatencyEngine.SAMPLE_RATE_HZ
        val totalRefSamples = (refRate * totalDurationSec).toInt()

        // Irregular musical burst timings across 300–3500 Hz so cross-correlation has a unique peak
        val rng = Random(42 + trueLagMs)
        val onsetTimes = mutableListOf<Double>()
        val onsetFreqs = mutableListOf<Double>()
        var tCursor = 0.25
        while (tCursor < totalDurationSec - 0.3) {
            onsetTimes += tCursor
            onsetFreqs += (380.0 + rng.nextDouble() * 2_400.0)
            tCursor += 0.28 + rng.nextDouble() * 0.24
        }

        fun signalAt(tSec: Double): Float {
            if (tSec < 0.0) return 0f
            var sum = 0.0
            for (k in onsetTimes.indices) {
                val dt = tSec - onsetTimes[k]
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

        val ring = AcousticLatencyEngine.ReferenceRingBuffer(capacityFrames = 750)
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
        val estimate = AcousticLatencyEngine.estimateLag(refFrames, micFrames, minLagMs = -150, maxLagMs = 5_000)

        assertNotNull("Expected non-null lag estimate for trueLagMs=$trueLagMs", estimate)
        assertTrue(
            "Expected confident lock for $trueLagMs ms, got lag=${estimate!!.lagMs}ms corr=${estimate.peakCorrelation} psr=${estimate.psr}",
            estimate.confident,
        )
        assertTrue(
            "Expected lag within ±20ms of $trueLagMs ms, got ${estimate.lagMs} ms",
            abs(estimate.lagMs - trueLagMs) <= 20,
        )
    }

    @Test
    fun estimatesZeroLagAccuratelyWhenTrackDoesNotLag() {
        runSyntheticLagScenario(trueLagMs = 0, totalDurationSec = 10.0, micStartSec = 6.0)
    }

    @Test
    fun estimatesModerateBluetoothLagWithin20Ms() {
        runSyntheticLagScenario(trueLagMs = 480, totalDurationSec = 10.0, micStartSec = 6.0)
    }

    @Test
    fun estimatesExtremeCarNavLagUpTo5000MsWithin20Ms() {
        runSyntheticLagScenario(trueLagMs = 4_620, totalDurationSec = 12.0, micStartSec = 6.5)
    }

    @Test
    fun rejectsUncorrelatedNoiseWithoutFalsePositiveLock() {
        val refRate = 48_000
        val micRate = AcousticLatencyEngine.SAMPLE_RATE_HZ
        val rng = Random(99)
        val ring = AcousticLatencyEngine.ReferenceRingBuffer(capacityFrames = 750)
        val block = AudioBlock(channelCount = 2, capacityFrames = 1024)
        val startNanos = 20_000_000_000L

        var cursor = 0
        val totalRef = refRate * 10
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

        val micCount = micRate * 3
        val micNoise = FloatArray(micCount) { (rng.nextFloat() * 2f - 1f) * 0.2f }
        val micEndNanos = startNanos + 9_500_000_000L

        val estimate = AcousticLatencyEngine.estimateLag(
            refFrames = ring.snapshot(),
            micFrames = AcousticLatencyEngine.extractFramesFromMono16k(micNoise, micCount, micEndNanos),
            minLagMs = -150,
            maxLagMs = 5_000,
        )
        assertFalse(
            "Uncorrelated cabin noise must NOT produce a confident lag lock (got $estimate)",
            estimate?.confident == true,
        )
    }
}
