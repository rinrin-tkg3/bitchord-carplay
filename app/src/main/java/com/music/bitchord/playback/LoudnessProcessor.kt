package com.music.bitchord.playback

import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.LoudnessMeter
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * Loudness normalization, applied inside one player's own DSP chain, plus the
 * peak limiter that keeps the result — and a crossfade built on it — from
 * clipping.
 *
 * ## Known vs. live-measured tracks
 *
 * - When [knownGainFor] returns a non-null linear gain (normalization disabled
 *   -> 1.0, or the track already has a YouTube/persisted/scanned loudness figure),
 *   that exact constant gain is applied from sample 0 with zero metering overhead.
 * - When [knownGainFor] returns `null` and [liveMeasureEnabled] is true (e.g.,
 *   a downloaded/cached/local/addon/NewPipe track with no stored figure yet),
 *   an allocation-free ITU-R BS.1770-4 [LoudnessMeter] measures the pre-gain
 *   decoded PCM in real time, begins gliding toward -14 LUFS within ~0.7 s,
 *   refines gently so volume drift is never audible, and reports the measured
 *   loudness via [onLiveLoudnessUpdated] so [LoudnessStore] persists it for
 *   future plays.
 * - When [knownGainFor] is null (unit tests / standalone usage), falls back to
 *   [gainFor] with no live metering.
 */
class LoudnessProcessor {

    /** Linear gain for a media id: 1 when unknown or normalization is off. Must be thread-safe. */
    @Volatile
    var gainFor: (String) -> Float = { 1f }

    /**
     * Optional nullable lookup distinguishing "known gain (including 1.0 when disabled)"
     * from "normalization enabled, track loudness unknown yet -> run live meter".
     */
    @Volatile
    var knownGainFor: ((String) -> Float?)? = null

    /**
     * Enables real-time BS.1770-4 metering on the audio thread when [knownGainFor]
     * returns null. Kept false by default so standalone processors stay bit-exact
     * unless explicitly enabled by [PlaybackService].
     */
    @Volatile
    var liveMeasureEnabled: Boolean = false

    /**
     * Invoked at most once per meter refresh (~1 s after opening) when live
     * metering produces or refines a `loudnessDb` (relative to -14 LUFS).
     * Must be non-blocking and thread-safe.
     */
    @Volatile
    var onLiveLoudnessUpdated: ((mediaId: String, loudnessDb: Double, trusted: Boolean) -> Unit)? = null

    /** The track this chain is currently processing. */
    @Volatile
    var mediaId: String? = null

    /** The track that follows [mediaId] gaplessly on this player, if any. */
    @Volatile
    var nextMediaId: String? = null

    @Volatile
    private var trimTarget = 1f

    /**
     * Keeps the limiter running even with no gain of this stage's own to
     * apply. Set by [com.music.bitchord.playback.audio.DspChain] before every
     * block, on the audio thread, from whether the equaliser is shaping it.
     */
    var holdLimiter = false

    private val meter = LoudnessMeter()
    private var measuredMediaId: String? = null
    private var liveTargetGain = 1f
    private var liveTrackFrames = 0L
    private var liveLastPublishedBlocks = 0

    @Volatile
    private var lastLiveMediaId: String? = null

    @Volatile
    private var lastLiveLoudnessDb: Double? = null

    private var sampleRate = 0
    private var channelCount = 0
    private var currentGain = 1f
    private var currentTrim = 1f
    private var reduction = 1f
    private var glideCoef = 1f
    private var refineGlideCoef = 1f
    private var releaseCoef = 1f
    private var openingFrames = 0L

    /** Set by anything that breaks continuity, so the next block jumps rather than glides. */
    @Volatile
    private var snap = true

    /** Latest live-measured `loudnessDb` (relative to -14 LUFS) for [id], if any. */
    fun liveLoudnessDbFor(id: String): Double? =
        if (lastLiveMediaId == id) lastLiveLoudnessDb else null

    /** Points this chain at a track, and the one after it. Called from the app thread. */
    fun track(mediaId: String?, nextMediaId: String?) {
        if (mediaId != this.mediaId) {
            this.mediaId = mediaId
            snap = true
        }
        this.nextMediaId = nextMediaId
    }

    /**
     * Headroom taken off this track while it overlaps another: 1 between
     * transitions, a little lower during one. Glided on the audio thread.
     */
    fun setBlendTrim(value: Float) {
        trimTarget = value.coerceIn(MIN_TRIM, 1f)
    }

    fun onStreamBoundary() {
        nextMediaId?.let { mediaId = it }
        snap = true
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        glideCoef = coefficient(GLIDE_SECONDS, sampleRate)
        refineGlideCoef = coefficient(REFINE_GLIDE_SECONDS, sampleRate)
        releaseCoef = coefficient(RELEASE_SECONDS, sampleRate)
        openingFrames = (OPENING_SECONDS * sampleRate).toLong()
        if (sampleRate > 0 && channelCount > 0) {
            meter.configure(sampleRate, channelCount)
        }
        snap = true
    }

    fun flush() {
        reduction = 1f
        meter.flushTransient()
        snap = true
    }

    fun reset() {
        sampleRate = 0
        channelCount = 0
        reduction = 1f
        resetLiveMeter(null)
        snap = true
    }

    private fun resetLiveMeter(newMediaId: String?) {
        measuredMediaId = newMediaId
        meter.reset()
        liveTargetGain = if (liveMeasureEnabled && newMediaId != null) INITIAL_UNKNOWN_GAIN else 1f
        liveTrackFrames = 0L
        liveLastPublishedBlocks = 0
        lastLiveMediaId = newMediaId
        lastLiveLoudnessDb = null
    }

    /**
     * Ultra-fast zero-allocation opening RMS probe used on block #0..#N before
     * BS.1770-4 completes its first 400 ms gating block. Prevents any loud burst
     * on sample 0 of an unmeasured track by estimating instant loudness right on
     * the incoming block BEFORE scaling it.
     */
    private fun estimateOpeningGainForUnknownTrack(samples: FloatArray, frames: Int, channels: Int): Float {
        if (frames <= 0 || channels <= 0) return INITIAL_UNKNOWN_GAIN
        var sumSq = 0.0
        val sampleCount = frames * channels
        for (i in 0 until sampleCount) {
            val s = samples[i].toDouble()
            sumSq += s * s
        }
        // BS.1770-4 sums per-channel mean square (weight 1.0 for L/R).
        val meanSquareSum = sumSq / frames.toDouble()
        if (meanSquareSum <= 1e-9) return INITIAL_UNKNOWN_GAIN
        val approxLufs = -0.691 + 10.0 * log10(meanSquareSum)
        if (approxLufs <= OPENING_SILENCE_GATE_LUFS) {
            // Silent or gentle fade-in: keep safe modern mastering headroom (-5.5 dB)
            // so when drums/vocals hit moments later they never blast before BS.1770-4 settles.
            return INITIAL_UNKNOWN_GAIN
        }
        val targetGainDb = (LoudnessStore.TARGET_LUFS - approxLufs)
            .coerceIn(MIN_LIVE_GAIN_DB, INITIAL_UNKNOWN_MAX_GAIN_DB)
        return 10.0.pow(targetGainDb / 20.0).toFloat()
    }

    fun process(block: AudioBlock) {
        val frames = block.frameCount
        val channels = channelCount
        if (frames == 0 || channels < 1 || sampleRate <= 0) return

        val id = mediaId
        if (id != measuredMediaId) {
            resetLiveMeter(id)
            snap = true
        }

        val knownProvider = knownGainFor
        var useSlowRefine = false
        val targetGain: Float = if (knownProvider != null) {
            val known = id?.let { runCatching { knownProvider(it) }.getOrNull() }
            if (known != null) {
                known
            } else if (liveMeasureEnabled && id != null) {
                meter.process(block.samples, frames)
                liveTrackFrames += frames
                val lufs = meter.integratedLufs
                if (lufs != null) {
                    val loudnessDb = LoudnessStore.lufsToLoudnessDb(lufs)
                    val ceilingDb = if (meter.trusted) MAX_LIVE_GAIN_DB else PROVISIONAL_MAX_GAIN_DB
                    val gainDb = (-loudnessDb).coerceIn(MIN_LIVE_GAIN_DB, ceilingDb)
                    liveTargetGain = 10.0.pow(gainDb / 20.0).toFloat()
                    lastLiveMediaId = id
                    lastLiveLoudnessDb = loudnessDb
                    val blocks = meter.measuredBlocks
                    if (blocks != liveLastPublishedBlocks) {
                        liveLastPublishedBlocks = blocks
                        runCatching { onLiveLoudnessUpdated?.invoke(id, loudnessDb, meter.trusted) }
                    }
                } else {
                    // Before the first 400 ms BS.1770-4 block completes, tighten attenuation
                    // immediately if the opening block is louder than our -5.5 dB prior,
                    // eliminating any loud burst at 0:00.
                    val instantGain = estimateOpeningGainForUnknownTrack(block.samples, frames, channels)
                    if (snap || instantGain < liveTargetGain) {
                        liveTargetGain = instantGain
                    }
                }
                useSlowRefine = liveTrackFrames > openingFrames
                liveTargetGain
            } else {
                1f
            }
        } else {
            targetGain()
        }

        val targetTrim = trimTarget
        if (snap) {
            currentGain = targetGain
            currentTrim = targetTrim
            snap = false
        }
        // Parked: nothing to scale and nothing that could clip. Returning before
        // touching a sample keeps the chain bit-exact while normalization is off
        // or the track happens to need no correction.
        if (!holdLimiter && targetGain == 1f && targetTrim >= 1f &&
            abs(currentGain - 1f) < SETTLED && currentTrim >= 1f - SETTLED && reduction >= PARK_REDUCTION
        ) {
            currentGain = 1f
            currentTrim = 1f
            reduction = 1f
            return
        }

        val samples = block.samples
        var gain = currentGain
        var trim = currentTrim
        var gr = reduction
        val activeGlide = if (useSlowRefine) refineGlideCoef else glideCoef
        var index = 0
        for (frame in 0 until frames) {
            gain += (targetGain - gain) * activeGlide
            trim += (targetTrim - trim) * glideCoef
            val scale = gain * trim
            var peak = 0f
            for (channel in 0 until channels) {
                val magnitude = abs(samples[index + channel])
                if (magnitude > peak) peak = magnitude
            }
            peak *= scale
            val wanted = if (peak > LIMIT) LIMIT / peak else 1f
            gr = if (wanted < gr) wanted else gr + (wanted - gr) * releaseCoef
            val applied = scale * gr
            for (channel in 0 until channels) {
                samples[index + channel] *= applied
            }
            index += channels
        }
        currentGain = gain
        currentTrim = trim
        reduction = gr
    }

    private fun targetGain(): Float = mediaId?.let { runCatching { gainFor(it) }.getOrNull() } ?: 1f

    private fun coefficient(seconds: Double, rate: Int): Float =
        if (rate <= 0) 1f else (1.0 - exp(-1.0 / (seconds * rate))).toFloat()

    companion object {
        /** Just under full scale, so float and 16-bit outputs round the same way. */
        private const val LIMIT = 0.985f

        /** Never let a trim request take more than 6 dB off a track. */
        private const val MIN_TRIM = 0.5f

        /** Time constant for gain and trim changes: long enough not to zipper. */
        private const val GLIDE_SECONDS = 0.04

        /** Gentle creep for mid-track live loudness refinements so changes go unnoticed. */
        private const val REFINE_GLIDE_SECONDS = 1.5

        /** Opening window where the first live loudness estimate glides in swiftly. */
        private const val OPENING_SECONDS = 1.8

        /** How quickly the limiter lets go after a peak. */
        private const val RELEASE_SECONDS = 0.08

        private const val SETTLED = 1e-4f

        /** Little enough reduction left (about 0.25 dB) to drop it outright when parking. */
        private const val PARK_REDUCTION = 0.97f

        /** Live meter gain bounds (dB), matching PlaybackService's normalization range. */
        private const val MIN_LIVE_GAIN_DB = -15.0
        private const val MAX_LIVE_GAIN_DB = 9.0
        private const val PROVISIONAL_MAX_GAIN_DB = 4.0

        /**
         * Conservative initial attenuation for unmeasured tracks (~ -5.5 dB, matching
         * typical modern -8.5 LUFS mastering) so tracks never blast loud at 0:00 before
         * BS.1770-4 completes its first 400 ms gating block.
         */
        private const val INITIAL_UNKNOWN_GAIN_DB = -5.5
        private const val INITIAL_UNKNOWN_MAX_GAIN_DB = -2.5
        private const val OPENING_SILENCE_GATE_LUFS = -24.0
        private val INITIAL_UNKNOWN_GAIN = 10.0.pow(INITIAL_UNKNOWN_GAIN_DB / 20.0).toFloat()
    }
}
