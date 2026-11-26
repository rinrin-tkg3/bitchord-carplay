package com.music.bitchord.playback.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin acoustic delay estimator designed for noisy car cabins and Bluetooth A2DP speakers.
 *
 * Uses 8-band logarithmic mid-frequency positive spectral flux (300 Hz – 3600 Hz) at 50 Hz
 * (20 ms frame hop @ 16 kHz mono):
 * - Ignores <250 Hz car engine/road/tire rumble and >3.8 kHz wind/hiss.
 * - Survives Bluetooth SBC/AAC/LDAC codec phase shifts, speaker frequency response, and cabin reverb.
 * - Constant background noise produces near-zero temporal flux and cancels out naturally.
 * - Cross-correlates mic onset envelope against the audible reference ring buffer over
 *   lag [0 ms .. maxLagMs], refining the peak via 3-point parabolic interpolation (~5 ms precision)
 *   and gating acceptance on Peak-to-Sidelobe Ratio (PSR) + peak normalized correlation.
 */
object AcousticLatencyEngine {

    const val SAMPLE_RATE_HZ = 16_000
    const val FFT_SIZE = 512
    const val HOP_SAMPLES = 320 // 20 ms at 16 kHz -> 50 Hz frame rate
    const val FRAME_MS = 20
    const val NUM_BANDS = 8

    // 8 logarithmically spaced mid-frequency sub-bands (300 Hz .. 3600 Hz),
    // mapped to FFT bin ranges (bin k = k * 16000 / 512 = k * 31.25 Hz).
    private val BAND_BIN_EDGES = intArrayOf(10, 14, 19, 26, 36, 50, 68, 92, 116)

    private val HANN_WINDOW = FloatArray(FFT_SIZE) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))).toFloat()
    }

    // Precomputed twiddle tables for 512-point radix-2 FFT
    private val COS_TABLE = FloatArray(FFT_SIZE / 2) { i -> cos(-2.0 * PI * i / FFT_SIZE).toFloat() }
    private val SIN_TABLE = FloatArray(FFT_SIZE / 2) { i -> sin(-2.0 * PI * i / FFT_SIZE).toFloat() }
    private val BIT_REV = IntArray(FFT_SIZE).also { table ->
        val bits = Integer.numberOfTrailingZeros(FFT_SIZE)
        for (i in 0 until FFT_SIZE) {
            table[i] = Integer.reverse(i) ushr (32 - bits)
        }
    }

    data class Frame(
        val timestampNanos: Long,
        val flux: FloatArray, // length == NUM_BANDS
    )

    data class LagEstimate(
        val lagMs: Int,
        val peakCorrelation: Float,
        val psr: Float,
        val confident: Boolean,
    )

    /**
     * Reusable scratch buffers for zero-allocation frame feature extraction on the audio thread.
     */
    class FrameExtractor {
        private val real = FloatArray(FFT_SIZE)
        private val imag = FloatArray(FFT_SIZE)
        private val prevLogEnergy = FloatArray(NUM_BANDS)
        private var hasPrev = false

        fun reset() {
            prevLogEnergy.fill(0f)
            hasPrev = false
        }

        /**
         * Computes 8-band positive log-energy spectral flux from [FFT_SIZE] mono 16kHz samples
         * starting at [offset] (wrapping inside [ring] of length [ringLen]) and writes into [outFlux].
         */
        fun computeFluxCircular(
            ring: FloatArray,
            startIdx: Int,
            outFlux: FloatArray,
        ) {
            val mask = ring.size
            for (i in 0 until FFT_SIZE) {
                val sample = ring[(startIdx + i) % mask]
                val r = BIT_REV[i]
                real[r] = sample * HANN_WINDOW[i]
                imag[r] = 0f
            }
            fftInPlace(real, imag)
            extractBands(outFlux)
        }

        fun computeFluxLinear(samples: FloatArray, offset: Int, outFlux: FloatArray) {
            for (i in 0 until FFT_SIZE) {
                val sample = samples[offset + i]
                val r = BIT_REV[i]
                real[r] = sample * HANN_WINDOW[i]
                imag[r] = 0f
            }
            fftInPlace(real, imag)
            extractBands(outFlux)
        }

        private fun extractBands(outFlux: FloatArray) {
            for (b in 0 until NUM_BANDS) {
                val lo = BAND_BIN_EDGES[b]
                val hi = BAND_BIN_EDGES[b + 1]
                var power = 0f
                for (k in lo until hi) {
                    val re = real[k]
                    val im = imag[k]
                    power += re * re + im * im
                }
                val avgPower = power / (hi - lo)
                val logE = ln(1.0 + 12.0 * avgPower.toDouble()).toFloat()
                outFlux[b] = if (hasPrev) {
                    val diff = logE - prevLogEnergy[b]
                    if (diff > 0f) diff else 0f
                } else {
                    0f
                }
                prevLogEnergy[b] = logE
            }
            hasPrev = true
        }
    }

    private fun fftInPlace(real: FloatArray, imag: FloatArray) {
        var size = 2
        while (size <= FFT_SIZE) {
            val half = size ushr 1
            val step = FFT_SIZE / size
            var i = 0
            while (i < FFT_SIZE) {
                var k = 0
                for (j in i until i + half) {
                    val cosW = COS_TABLE[k]
                    val sinW = SIN_TABLE[k]
                    val l = j + half
                    val tRe = real[l] * cosW - imag[l] * sinW
                    val tIm = real[l] * sinW + imag[l] * cosW
                    real[l] = real[j] - tRe
                    imag[l] = imag[j] - tIm
                    real[j] += tRe
                    imag[j] += tIm
                    k += step
                }
                i += size
            }
            size = size shl 1
        }
    }

    /**
     * Extracts 50 Hz 8-band spectral flux frames from a contiguous 16 kHz mono buffer.
     * [endTimestampNanos] is the monotonic clock reading when the final sample was recorded.
     */
    fun extractFramesFromMono16k(
        samples: FloatArray,
        sampleCount: Int,
        endTimestampNanos: Long,
    ): List<Frame> {
        if (sampleCount < FFT_SIZE) return emptyList()
        val numFrames = (sampleCount - FFT_SIZE) / HOP_SAMPLES + 1
        if (numFrames <= 2) return emptyList()
        val extractor = FrameExtractor()
        val out = ArrayList<Frame>(numFrames)
        val hopNanos = (HOP_SAMPLES.toLong() * 1_000_000_000L) / SAMPLE_RATE_HZ
        val lastFrameCenterOffsetSamples = sampleCount - ((numFrames - 1) * HOP_SAMPLES + FFT_SIZE)
        val lastFrameEndNanos = endTimestampNanos -
            (lastFrameCenterOffsetSamples.toLong() * 1_000_000_000L) / SAMPLE_RATE_HZ

        for (f in 0 until numFrames) {
            val flux = FloatArray(NUM_BANDS)
            extractor.computeFluxLinear(samples, f * HOP_SAMPLES, flux)
            val ts = lastFrameEndNanos - ((numFrames - 1 - f).toLong() * hopNanos)
            out.add(Frame(ts, flux))
        }
        // Drop the first frame (flux is always 0 on frame 0 because there is no previous frame)
        return out.drop(1)
    }

    /**
     * Thread-safe ring buffer holding the last [capacityFrames] (default 750 = 15.0s)
     * of reference spectral flux frames fed from the audible player's Float32 PCM stream,
     * covering the full 0..5,000 ms Bluetooth lag range plus a 3.5s capture window.
     */
    class ReferenceRingBuffer(private val capacityFrames: Int = 750) {
        private val timestamps = LongArray(capacityFrames)
        private val fluxData = FloatArray(capacityFrames * NUM_BANDS)
        private var writeIndex = 0
        private var count = 0

        // Resampling accumulator from arbitrary input sample rate (44.1k / 48k / 96k) to 16k mono
        private val pcmRing = FloatArray(FFT_SIZE * 2)
        private var pcmWrite = 0
        private var pcmTotalSinceHop = 0
        private var pcmFilled = 0
        private var phase = 0.0
        private val extractor = FrameExtractor()
        private val scratchFlux = FloatArray(NUM_BANDS)
        private var lastSampleRate = 0

        @Synchronized
        fun reset() {
            writeIndex = 0
            count = 0
            pcmWrite = 0
            pcmTotalSinceHop = 0
            pcmFilled = 0
            phase = 0.0
            extractor.reset()
        }

        /**
         * Feeds one interleaved or planar Float32 [AudioBlock] from the audible sink.
         * [blockEndNanos] is `SystemClock.elapsedRealtimeNanos()` when the audio block is handed to AudioTrack.
         */
        @Synchronized
        fun pushAudioBlock(
            block: AudioBlock,
            sampleRateHz: Int,
            blockEndNanos: Long,
        ) {
            val frames = block.frameCount
            if (frames <= 0 || sampleRateHz <= 0) return
            if (sampleRateHz != lastSampleRate) {
                lastSampleRate = sampleRateHz
                pcmWrite = 0
                pcmTotalSinceHop = 0
                pcmFilled = 0
                phase = 0.0
                extractor.reset()
            }

            val chCount = block.channelCount.coerceAtLeast(1)
            val samples = block.samples
            val step = sampleRateHz.toDouble() / SAMPLE_RATE_HZ.toDouble()
            val invRateNanos = 1_000_000_000.0 / sampleRateHz.toDouble()
            var pos = phase

            while (pos < frames) {
                val idx = pos.toInt()
                val base = idx * chCount
                val mono = when (chCount) {
                    1 -> samples[base]
                    2 -> 0.5f * (samples[base] + samples[base + 1])
                    else -> {
                        var sum = 0f
                        for (c in 0 until chCount) sum += samples[base + c]
                        sum / chCount
                    }
                }
                pcmRing[pcmWrite] = mono
                pcmWrite = (pcmWrite + 1) % pcmRing.size
                if (pcmFilled < pcmRing.size) pcmFilled++
                pcmTotalSinceHop++

                if (pcmFilled >= FFT_SIZE && pcmTotalSinceHop >= HOP_SAMPLES) {
                    pcmTotalSinceHop -= HOP_SAMPLES
                    val startIdx = (pcmWrite - FFT_SIZE + pcmRing.size) % pcmRing.size
                    extractor.computeFluxCircular(pcmRing, startIdx, scratchFlux)
                    val remainingInputFrames = (frames - 1) - pos
                    val frameTs = blockEndNanos - (remainingInputFrames * invRateNanos).toLong()
                    appendFrameLocked(frameTs, scratchFlux)
                }
                pos += step
            }
            phase = pos - frames
        }

        private fun appendFrameLocked(tsNanos: Long, flux: FloatArray) {
            if (count > 0) {
                val prevSlot = (writeIndex - 1 + capacityFrames) % capacityFrames
                val delta = tsNanos - timestamps[prevSlot]
                // Drop stale pre-gap frames if playback paused/stalled/jumped so timeline stays smooth
                if (delta < -50_000_000L || delta > 250_000_000L) {
                    writeIndex = 0
                    count = 0
                }
            }
            timestamps[writeIndex] = tsNanos
            val base = writeIndex * NUM_BANDS
            System.arraycopy(flux, 0, fluxData, base, NUM_BANDS)
            writeIndex = (writeIndex + 1) % capacityFrames
            if (count < capacityFrames) count++
        }

        @Synchronized
        fun snapshot(): List<Frame> {
            if (count == 0) return emptyList()
            val result = ArrayList<Frame>(count)
            val start = (writeIndex - count + capacityFrames) % capacityFrames
            for (i in 0 until count) {
                val slot = (start + i) % capacityFrames
                val copy = FloatArray(NUM_BANDS)
                System.arraycopy(fluxData, slot * NUM_BANDS, copy, 0, NUM_BANDS)
                result.add(Frame(timestamps[slot], copy))
            }
            return result
        }
    }

    /**
     * Estimates how many milliseconds the microphone audio lags behind the reference playback audio.
     *
     * Positive [LagEstimate.lagMs] means the sound heard by the microphone arrived LATER than
     * the reference playhead timeline (car-nav Bluetooth lag: 0 ms .. +5,000 ms).
     */
    fun estimateLag(
        refFrames: List<Frame>,
        micFrames: List<Frame>,
        minLagMs: Int = -150,
        maxLagMs: Int = 5_000,
    ): LagEstimate? {
        if (refFrames.size < 40 || micFrames.size < 40) return null

        val micCount = micFrames.size
        val refCount = refFrames.size

        // Normalize mic spectral flux per band (zero-mean, unit-variance) so gain & EQ cancel out
        val micNorm = normalizePerBand(micFrames) ?: return null
        val refNorm = normalizePerBand(refFrames) ?: return null

        // Map each mic frame timestamp onto the reference timeline.
        // Because both streams have identical 20 ms hop spacing, aligning the first mic frame
        // gives a clean integer frame shift `baseOffset` such that:
        //   ref[i + baseOffset - lagFrames] corresponds to mic[i] delayed by lagFrames * 20 ms.
        val refStartNs = refFrames.first().timestampNanos
        val refEndNs = refFrames.last().timestampNanos
        val refDurationNs = (refEndNs - refStartNs).coerceAtLeast(1L)
        val nsPerRefFrame = refDurationNs.toDouble() / (refCount - 1).coerceAtLeast(1)
        if (nsPerRefFrame < 10_000_000.0 || nsPerRefFrame > 35_000_000.0) {
            // Reference buffer had a pause/discontinuity gap; skip this window cleanly
            return null
        }

        val micStartNs = micFrames.first().timestampNanos
        val micZeroLagRefIdx = (micStartNs - refStartNs) / nsPerRefFrame

        val minShiftFrames = minLagMs / FRAME_MS
        val maxShiftFrames = maxLagMs / FRAME_MS
        val numShifts = maxShiftFrames - minShiftFrames + 1
        if (numShifts <= 5) return null

        val scores = FloatArray(numShifts)
        val validFlags = BooleanArray(numShifts)

        var bestIdx = -1
        var bestScore = Float.NEGATIVE_INFINITY

        for (s in 0 until numShifts) {
            val lagFrames = minShiftFrames + s
            // Sound heard at mic time T came from reference time (T - lag)
            val refStartForMic0 = kotlin.math.round(micZeroLagRefIdx - lagFrames).toInt()
            val overlapStart = maxOf(0, -refStartForMic0)
            val overlapEnd = minOf(micCount, refCount - refStartForMic0)
            val overlap = overlapEnd - overlapStart
            if (overlap < 35) continue

            var dot = 0.0
            var micSq = 0.0
            var refSq = 0.0
            for (i in overlapStart until overlapEnd) {
                val mBase = i * NUM_BANDS
                val rBase = (i + refStartForMic0) * NUM_BANDS
                for (b in 0 until NUM_BANDS) {
                    val mv = micNorm[mBase + b]
                    val rv = refNorm[rBase + b]
                    dot += mv * rv
                    micSq += mv * mv
                    refSq += rv * rv
                }
            }
            val denom = sqrt(micSq * refSq)
            val corr = if (denom > 1e-6) (dot / denom).toFloat() else 0f
            scores[s] = corr
            validFlags[s] = true
            if (corr > bestScore) {
                bestScore = corr
                bestIdx = s
            }
        }

        if (bestIdx < 0) return null

        // Compute Peak-to-Sidelobe Ratio excluding ±140 ms (7 frames) around the peak
        val excludeRadius = 7
        var sum = 0.0
        var sumSq = 0.0
        var sideCount = 0
        for (s in 0 until numShifts) {
            if (!validFlags[s]) continue
            if (kotlin.math.abs(s - bestIdx) <= excludeRadius) continue
            val v = scores[s].toDouble()
            sum += v
            sumSq += v * v
            sideCount++
        }
        if (sideCount < 10) return null
        val mean = sum / sideCount
        val variance = (sumSq / sideCount - mean * mean).coerceAtLeast(1e-8)
        val std = sqrt(variance)
        val psr = ((bestScore - mean) / std).toFloat()

        // Parabolic sub-frame interpolation for ~5 ms accuracy
        var refinedShift = (minShiftFrames + bestIdx).toDouble()
        if (bestIdx > 0 && bestIdx < numShifts - 1 && validFlags[bestIdx - 1] && validFlags[bestIdx + 1]) {
            val y0 = scores[bestIdx - 1].toDouble()
            val y1 = scores[bestIdx].toDouble()
            val y2 = scores[bestIdx + 1].toDouble()
            val denom = (y0 - 2.0 * y1 + y2)
            if (kotlin.math.abs(denom) > 1e-6) {
                val delta = (0.5 * (y0 - y2) / denom).coerceIn(-0.5, 0.5)
                refinedShift += delta
            }
        }

        // Exact residual sub-frame timestamp alignment
        val exactZeroLagShift = micZeroLagRefIdx - kotlin.math.round(micZeroLagRefIdx)
        val lagMs = kotlin.math.round((refinedShift + exactZeroLagShift) * FRAME_MS).toInt()
        val confident = bestScore >= 0.22f && psr >= 3.6f && lagMs in minLagMs..maxLagMs

        return LagEstimate(
            lagMs = lagMs,
            peakCorrelation = bestScore,
            psr = psr,
            confident = confident,
        )
    }

    private fun normalizePerBand(frames: List<Frame>): FloatArray? {
        val n = frames.size
        val out = FloatArray(n * NUM_BANDS)
        var activeBands = 0
        for (b in 0 until NUM_BANDS) {
            var sum = 0.0
            for (i in 0 until n) sum += frames[i].flux[b]
            val mean = sum / n
            var varSum = 0.0
            for (i in 0 until n) {
                val d = frames[i].flux[b] - mean
                varSum += d * d
            }
            val std = sqrt(varSum / n)
            if (std > 1e-5) {
                activeBands++
                val invStd = (1.0 / std).toFloat()
                val m = mean.toFloat()
                for (i in 0 until n) {
                    out[i * NUM_BANDS + b] = (frames[i].flux[b] - m) * invStd
                }
            }
        }
        return if (activeBands >= 3) out else null
    }
}
