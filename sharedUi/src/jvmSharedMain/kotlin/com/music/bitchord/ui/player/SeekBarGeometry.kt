package com.music.bitchord.ui.player

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pure geometry and phase-stepping math for BitChord's seek bar styles, kept
 * pure so JVM unit tests can exhaustively verify zero-protrusion, zero-gap,
 * and zero-jump play/pause invariants across all track positions.
 */
internal object SeekBarGeometry {

    data class DashSegment(val left: Float, val right: Float) {
        val width: Float get() = right - left
    }

    /**
     * Horizontal center of a vertical pill thumb of width [thumbWidthPx] clamped
     * cleanly inside `[thumbWidthPx / 2, widthPx - thumbWidthPx / 2]`.
     */
    fun thumbCenterX(fraction: Float, widthPx: Float, thumbWidthPx: Float): Float {
        if (widthPx <= 0f) return 0f
        val half = (thumbWidthPx / 2f).coerceAtMost(widthPx / 2f)
        return (widthPx * fraction.coerceIn(0f, 1f)).coerceIn(half, (widthPx - half).coerceAtLeast(half))
    }

    /**
     * Computes the `progress` fraction to pass to Material 3's
     * `LinearWavyProgressIndicator` (with `gapSize = 0.dp` and rounded caps) so
     * that BOTH the wavy active path's right ink edge AND the straight unplayed
     * track's left ink edge meet at the exact centerline [thumbCenterX] of the
     * vertical pill thumb — eliminating wave protrusion past the right edge of
     * the bar as well as any empty gap between the bar and the unplayed track.
     */
    fun wavyIndicatorProgress(
        fraction: Float,
        widthPx: Float,
        strokeWidthPx: Float,
        thumbWidthPx: Float,
    ): Float {
        val clamped = fraction.coerceIn(0f, 1f)
        if (widthPx <= 0f) return clamped
        val thumbX = thumbCenterX(clamped, widthPx, thumbWidthPx)
        val capWidth = (strokeWidthPx / 2f).coerceAtLeast(0f)
        return ((thumbX - capWidth) / widthPx).coerceIn(0f, 1f)
    }

    /**
     * Computes fixed-grid rounded dash segments for the unplayed track starting
     * right at [unplayedStartX]. Because dashes stay locked to integer multiples
     * of `dashWidthPx + dashGapPx` while partially covered leading dashes trim
     * smoothly at [unplayedStartX], the dashes never crawl during playback AND
     * never leave a wide blank hole beside the vertical playhead bar.
     */
    fun computeDashedSegments(
        unplayedStartX: Float,
        widthPx: Float,
        dashWidthPx: Float,
        dashGapPx: Float,
        minSegmentWidthPx: Float,
    ): List<DashSegment> {
        if (widthPx <= 0f || dashWidthPx <= 0f || unplayedStartX >= widthPx) return emptyList()
        val step = dashWidthPx + dashGapPx.coerceAtLeast(0f)
        if (step <= 0f) return emptyList()

        val startCell = max(0, floor(unplayedStartX / step).toInt())
        val result = ArrayList<DashSegment>()
        var cell = startCell
        while (true) {
            val rawLeft = cell * step
            if (rawLeft >= widthPx) break
            val rawRight = min(rawLeft + dashWidthPx, widthPx)
            val clippedLeft = max(rawLeft, unplayedStartX)
            if (rawRight - clippedLeft >= minSegmentWidthPx) {
                result.add(DashSegment(left = clippedLeft, right = rawRight))
            }
            cell++
        }
        return result
    }

    /**
     * Computes fixed-grid dot center X coordinates for the unplayed track right
     * after the arrow playhead's right edge [tipRightEdgeX], keeping dots locked
     * to a stationary grid with tight clearance (at most `minClearancePx + dotStepPx`).
     */
    fun computeDottedCenters(
        tipRightEdgeX: Float,
        widthPx: Float,
        dotRadiusPx: Float,
        dotStepPx: Float,
        minClearancePx: Float,
    ): List<Float> {
        if (widthPx <= 0f || dotRadiusPx <= 0f || dotStepPx <= 0f) return emptyList()
        val minCenterX = tipRightEdgeX + minClearancePx.coerceAtLeast(0f) + dotRadiusPx
        val maxCenterX = widthPx - dotRadiusPx
        if (minCenterX > maxCenterX) return emptyList()

        // Anchor grid so the first dot on an empty bar sits cleanly at dotRadiusPx.
        val firstIndex = max(0, ceil((minCenterX - dotRadiusPx) / dotStepPx).toInt())
        val result = ArrayList<Float>()
        var idx = firstIndex
        while (true) {
            val cx = dotRadiusPx + idx * dotStepPx
            if (cx > maxCenterX) break
            result.add(cx)
            idx++
        }
        return result
    }

    /**
     * Advances a continuous wave phase (radians in `[0, 2π)`) without ever
     * snapping back to 0 on pause or resume. As [amplitudeFactor] decays to 0 on
     * pause, phase smoothly decelerates to rest alongside the flattening wave.
     */
    fun advanceContinuousWavePhase(
        currentPhaseRad: Float,
        deltaSec: Float,
        angularVelocityRadPerSec: Float,
        amplitudeFactor: Float,
    ): Float {
        if (deltaSec <= 0f || amplitudeFactor <= 0.0001f) return currentPhaseRad
        val twoPi = (2.0 * PI).toFloat()
        val effectiveSpeed = angularVelocityRadPerSec * (0.20f + 0.80f * amplitudeFactor.coerceIn(0f, 1f))
        val next = (currentPhaseRad + deltaSec * effectiveSpeed) % twoPi
        return if (next < 0f) next + twoPi else next
    }
}
