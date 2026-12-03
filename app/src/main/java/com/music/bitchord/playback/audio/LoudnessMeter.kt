package com.music.bitchord.playback.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/**
 * Gated loudness measurement to ITU-R BS.1770-4 / EBU R 128.
 *
 * Used in two places:
 * - On the audio thread inside [com.music.bitchord.playback.LoudnessProcessor]
 *   whenever a playing track has no known loudness figure yet (streaming tracks
 *   whose source provided no metadata, HLS/DASH packages, or local files before
 *   the background scan finishes).
 * - Off-thread inside [com.music.bitchord.playback.LocalLoudnessAnalyzer] to
 *   measure downloaded and local audio files in a few hundred milliseconds.
 *
 * K-weighting coefficients are derived from the analogue prototype for the
 * actual sample rate (so 44.1 kHz, 48 kHz, 96 kHz etc. all match BS.1770-4).
 * Audio-thread processing is allocation-free once [configure] has been called.
 */
class LoudnessMeter {

    private var sampleRate: Int = 0
    private var channelCount: Int = 0

    /** Frames in one 100 ms sub-block. Four of these make a 400 ms gating block. */
    private var subBlockFrames: Int = 0

    // K-weighting stage 1 (high shelf) and stage 2 (high pass), Direct Form I.
    private var shelfB0 = 0.0
    private var shelfB1 = 0.0
    private var shelfB2 = 0.0
    private var shelfA1 = 0.0
    private var shelfA2 = 0.0
    private var hpB0 = 0.0
    private var hpB1 = 0.0
    private var hpB2 = 0.0
    private var hpA1 = 0.0
    private var hpA2 = 0.0

    /** Two input and two output histories per channel, per stage. */
    private var shelfX1 = DoubleArray(0)
    private var shelfX2 = DoubleArray(0)
    private var shelfY1 = DoubleArray(0)
    private var shelfY2 = DoubleArray(0)
    private var hpX1 = DoubleArray(0)
    private var hpX2 = DoubleArray(0)
    private var hpY1 = DoubleArray(0)
    private var hpY2 = DoubleArray(0)

    /** Sum of squares of K-weighted samples in the sub-block being filled. */
    private var subSum = DoubleArray(0)
    private var subFilled = 0

    /**
     * Mean square of each of the last four completed sub-blocks, per channel,
     * as a flat `[slot * channelCount + channel]` ring. A gating block is the
     * mean of all four.
     */
    private var ring = DoubleArray(0)
    private var ringPos = 0
    private var ringFilled = 0

    /** Per-channel BS.1770-4 weights (1.0 for L/R/C, 0.0 for LFE, 1.41 for surround). */
    private var channelWeights = DoubleArray(0)

    /** Per gating block: its weighted power, and that power as a loudness. */
    private var blockPower = DoubleArray(0)
    private var blockLoudness = DoubleArray(0)
    private var blockCount = 0

    /** Highest absolute sample seen, before any gain. Never decreases. */
    var peak: Float = 0f
        private set

    /** Blocks measured so far, whether or not they survived gating. */
    val measuredBlocks: Int get() = blockCount

    /** Seconds of audio the measurement has seen. */
    val measuredSeconds: Double get() = blockCount * BLOCK_STEP_SECONDS

    /**
     * Integrated loudness in LUFS, or null while too little has been heard
     * (fewer than [EARLY_BLOCKS], or nothing above the absolute gate).
     */
    @Volatile
    var integratedLufs: Double? = null
        private set

    /** Whether [integratedLufs] has heard enough audio to be treated as settled. */
    val trusted: Boolean get() = blockCount >= MIN_BLOCKS

    /**
     * Sizes the meter for a stream and derives K-weighting for its sample rate.
     *
     * Block history and [peak] survive a rate change (e.g. a mid-track quality
     * upgrade from 48 kHz Opus to 44.1 kHz FLAC). A channel count change resets
     * history since per-channel accumulators change shape.
     */
    fun configure(sampleRate: Int, channelCount: Int) {
        require(sampleRate > 0) { "sampleRate must be positive: $sampleRate" }
        require(channelCount > 0) { "channelCount must be positive: $channelCount" }

        if (channelCount != this.channelCount) {
            this.channelCount = channelCount
            shelfX1 = DoubleArray(channelCount)
            shelfX2 = DoubleArray(channelCount)
            shelfY1 = DoubleArray(channelCount)
            shelfY2 = DoubleArray(channelCount)
            hpX1 = DoubleArray(channelCount)
            hpX2 = DoubleArray(channelCount)
            hpY1 = DoubleArray(channelCount)
            hpY2 = DoubleArray(channelCount)
            subSum = DoubleArray(channelCount)
            ring = DoubleArray(RING_SLOTS * channelCount)
            channelWeights = weightsFor(channelCount)
            reset()
        }

        this.sampleRate = sampleRate
        subBlockFrames = (sampleRate / SUB_BLOCKS_PER_SECOND).coerceAtLeast(1)
        deriveCoefficients(sampleRate)

        if (blockPower.size != MAX_BLOCKS) {
            blockPower = DoubleArray(MAX_BLOCKS)
            blockLoudness = DoubleArray(MAX_BLOCKS)
        }

        clearTransient()
    }

    /** Clears filter memory and partial sub-block, keeping measured history (e.g. on seek). */
    fun flushTransient() {
        clearTransient()
    }

    /** Forgets the track entirely. For a track change. */
    fun reset() {
        clearTransient()
        blockCount = 0
        peak = 0f
        integratedLufs = null
    }

    /**
     * Forces a final two-gate integration over all blocks collected so far,
     * for offline file scans that finish between periodic refresh intervals.
     */
    fun finish(): Double? {
        if (blockCount < EARLY_BLOCKS) return null
        val result = computeIntegrated()
        integratedLufs = result
        return result
    }

    private fun clearTransient() {
        shelfX1.fill(0.0)
        shelfX2.fill(0.0)
        shelfY1.fill(0.0)
        shelfY2.fill(0.0)
        hpX1.fill(0.0)
        hpX2.fill(0.0)
        hpY1.fill(0.0)
        hpY2.fill(0.0)
        subSum.fill(0.0)
        ring.fill(0.0)
        subFilled = 0
        ringPos = 0
        ringFilled = 0
    }

    /**
     * Measures [frameCount] interleaved float frames from [samples] starting at
     * index 0, without modifying them.
     */
    fun process(samples: FloatArray, frameCount: Int) {
        val channels = channelCount
        if (frameCount <= 0 || channels <= 0 || sampleRate <= 0) return
        if (blockCount >= MAX_BLOCKS) return

        var index = 0
        for (frame in 0 until frameCount) {
            for (channel in 0 until channels) {
                val sample = samples[index++]
                if (sample.isNaN()) continue

                val magnitude = abs(sample)
                if (magnitude > peak) peak = magnitude

                // Stage 1: high shelf.
                val x = sample.toDouble()
                val shelfOut = shelfB0 * x + shelfB1 * shelfX1[channel] + shelfB2 * shelfX2[channel] -
                    shelfA1 * shelfY1[channel] - shelfA2 * shelfY2[channel]
                shelfX2[channel] = shelfX1[channel]
                shelfX1[channel] = x
                shelfY2[channel] = shelfY1[channel]
                shelfY1[channel] = shelfOut

                // Stage 2: high pass.
                val hpOut = hpB0 * shelfOut + hpB1 * hpX1[channel] + hpB2 * hpX2[channel] -
                    hpA1 * hpY1[channel] - hpA2 * hpY2[channel]
                hpX2[channel] = hpX1[channel]
                hpX1[channel] = shelfOut
                hpY2[channel] = hpY1[channel]
                hpY1[channel] = hpOut

                subSum[channel] += hpOut * hpOut
            }

            if (++subFilled >= subBlockFrames) {
                closeSubBlock()
                if (blockCount >= MAX_BLOCKS) return
            }
        }
    }

    /**
     * Feeds [frameCount] interleaved 16-bit PCM frames from [samples] (in
     * [-32768, 32767]) for fast off-thread file scanning without allocating an
     * intermediate FloatArray.
     */
    fun processPcm16(samples: ShortArray, frameCount: Int) {
        val channels = channelCount
        if (frameCount <= 0 || channels <= 0 || sampleRate <= 0) return
        if (blockCount >= MAX_BLOCKS) return

        var index = 0
        for (frame in 0 until frameCount) {
            for (channel in 0 until channels) {
                val sample = samples[index++] * INV_PCM16
                val magnitude = abs(sample)
                if (magnitude > peak) peak = magnitude

                val x = sample.toDouble()
                val shelfOut = shelfB0 * x + shelfB1 * shelfX1[channel] + shelfB2 * shelfX2[channel] -
                    shelfA1 * shelfY1[channel] - shelfA2 * shelfY2[channel]
                shelfX2[channel] = shelfX1[channel]
                shelfX1[channel] = x
                shelfY2[channel] = shelfY1[channel]
                shelfY1[channel] = shelfOut

                val hpOut = hpB0 * shelfOut + hpB1 * hpX1[channel] + hpB2 * hpX2[channel] -
                    hpA1 * hpY1[channel] - hpA2 * hpY2[channel]
                hpX2[channel] = hpX1[channel]
                hpX1[channel] = shelfOut
                hpY2[channel] = hpY1[channel]
                hpY1[channel] = hpOut

                subSum[channel] += hpOut * hpOut
            }

            if (++subFilled >= subBlockFrames) {
                closeSubBlock()
                if (blockCount >= MAX_BLOCKS) return
            }
        }
    }

    private fun closeSubBlock() {
        val channels = channelCount
        val frames = subFilled.toDouble()
        val slotBase = ringPos * channels
        for (channel in 0 until channels) {
            ring[slotBase + channel] = subSum[channel] / frames
            subSum[channel] = 0.0
        }
        subFilled = 0
        ringPos = (ringPos + 1) % RING_SLOTS
        if (ringFilled < RING_SLOTS) {
            ringFilled++
            if (ringFilled < RING_SLOTS) return
        }

        var power = 0.0
        for (channel in 0 until channels) {
            val weight = channelWeights[channel]
            if (weight == 0.0) continue
            var meanSquare = 0.0
            for (slot in 0 until RING_SLOTS) {
                meanSquare += ring[slot * channels + channel]
            }
            power += weight * (meanSquare / RING_SLOTS)
        }

        blockPower[blockCount] = power
        blockLoudness[blockCount] = if (power > 0.0) {
            LOUDNESS_OFFSET + 10.0 * log10(power)
        } else {
            Double.NEGATIVE_INFINITY
        }
        blockCount++

        if (blockCount >= EARLY_BLOCKS &&
            (blockCount < MIN_BLOCKS || blockCount % REFRESH_EVERY_BLOCKS == 0)
        ) {
            integratedLufs = computeIntegrated()
        }
    }

    private fun computeIntegrated(): Double? {
        var absoluteSum = 0.0
        var absoluteCount = 0
        for (i in 0 until blockCount) {
            if (blockLoudness[i] > ABSOLUTE_GATE_LUFS) {
                absoluteSum += blockPower[i]
                absoluteCount++
            }
        }
        if (absoluteCount == 0) return null

        val relativeThreshold =
            LOUDNESS_OFFSET + 10.0 * log10(absoluteSum / absoluteCount) - RELATIVE_GATE_LU

        var gatedSum = 0.0
        var gatedCount = 0
        for (i in 0 until blockCount) {
            val loudness = blockLoudness[i]
            if (loudness > ABSOLUTE_GATE_LUFS && loudness > relativeThreshold) {
                gatedSum += blockPower[i]
                gatedCount++
            }
        }
        if (gatedCount == 0 || gatedSum <= 0.0) return null

        return LOUDNESS_OFFSET + 10.0 * log10(gatedSum / gatedCount)
    }

    private fun deriveCoefficients(rate: Int) {
        val shelfK = tan(Math.PI * SHELF_F0_HZ / rate)
        val vh = 10.0.pow(SHELF_GAIN_DB / 20.0)
        val vb = vh.pow(SHELF_VB_EXPONENT)
        val shelfDen = 1.0 + shelfK / SHELF_Q + shelfK * shelfK
        shelfB0 = (vh + vb * shelfK / SHELF_Q + shelfK * shelfK) / shelfDen
        shelfB1 = 2.0 * (shelfK * shelfK - vh) / shelfDen
        shelfB2 = (vh - vb * shelfK / SHELF_Q + shelfK * shelfK) / shelfDen
        shelfA1 = 2.0 * (shelfK * shelfK - 1.0) / shelfDen
        shelfA2 = (1.0 - shelfK / SHELF_Q + shelfK * shelfK) / shelfDen

        val hpK = tan(Math.PI * HIGHPASS_F0_HZ / rate)
        val hpDen = 1.0 + hpK / HIGHPASS_Q + hpK * hpK
        hpB0 = 1.0
        hpB1 = -2.0
        hpB2 = 1.0
        hpA1 = 2.0 * (hpK * hpK - 1.0) / hpDen
        hpA2 = (1.0 - hpK / HIGHPASS_Q + hpK * hpK) / hpDen
    }

    private fun weightsFor(channels: Int): DoubleArray = when (channels) {
        // Standard SMPTE / Android 5.1 layout: L, R, C, LFE, Ls, Rs
        6 -> doubleArrayOf(1.0, 1.0, 1.0, 0.0, 1.41, 1.41)
        // Standard 7.1 layout: L, R, C, LFE, Ls, Rs, Lrs, Rrs
        8 -> doubleArrayOf(1.0, 1.0, 1.0, 0.0, 1.41, 1.41, 1.41, 1.41)
        else -> DoubleArray(channels) { 1.0 }
    }

    companion object {
        /** The -0.691 dB offset BS.1770 applies to every loudness figure. */
        const val LOUDNESS_OFFSET = -0.691

        /** Blocks quieter than this never count, however quiet the track is. */
        const val ABSOLUTE_GATE_LUFS = -70.0

        /** The relative gate sits this far below the absolutely-gated mean. */
        const val RELATIVE_GATE_LU = 10.0

        /** Four overlapping 100 ms sub-blocks make one 400 ms gating block. */
        const val RING_SLOTS = 4
        const val SUB_BLOCKS_PER_SECOND = 10
        const val BLOCK_STEP_SECONDS = 1.0 / SUB_BLOCKS_PER_SECOND

        /**
         * First loudness estimate at ~700 ms (one 400 ms window plus three
         * 100 ms steps), allowing early leveling during the opening.
         */
        const val EARLY_BLOCKS = 4

        /** Roughly three seconds of audio before the measurement is treated as settled. */
        const val MIN_BLOCKS = 30

        /** Re-integrate once a second after the opening phase. */
        const val REFRESH_EVERY_BLOCKS = 10

        /** Ten minutes cap to keep memory bounded on long mixes. */
        const val MAX_BLOCKS = 6000

        private const val INV_PCM16 = 1f / 32768f

        private const val SHELF_F0_HZ = 1681.974450955533
        private const val SHELF_GAIN_DB = 3.999843853973347
        private const val SHELF_Q = 0.7071752369554196
        private const val SHELF_VB_EXPONENT = 0.4996667741545416
        private const val HIGHPASS_F0_HZ = 38.13547087602444
        private const val HIGHPASS_Q = 0.5003270373238773
    }
}
