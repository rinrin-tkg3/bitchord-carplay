package com.music.bitchord.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class SeekBarGeometryTest {

    @Test
    fun wavyIndicatorSeamsMeetInsideVerticalThumbWithZeroGapAndZeroProtrusion() {
        val widthPx = 960f
        val strokePx = 12f // 4.0dp @ 3x
        val capWidth = strokePx / 2f
        val thumbW = 13.8f // 4.6dp @ 3x
        val halfThumb = thumbW / 2f

        for (step in 0..200) {
            val fraction = step / 200f
            val thumbX = SeekBarGeometry.thumbCenterX(fraction, widthPx, thumbW)
            val indicatorProgress = SeekBarGeometry.wavyIndicatorProgress(
                fraction = fraction,
                widthPx = widthPx,
                strokeWidthPx = strokePx,
                thumbWidthPx = thumbW,
            )
            assertTrue("Progress in [0, 1]", indicatorProgress in 0f..1f)

            val barHead = indicatorProgress * widthPx
            if (barHead >= capWidth) {
                val adjustedBarHead = barHead.coerceIn(capWidth, widthPx - capWidth)
                // Material 3 wave right ink edge = adjustedBarHead + capWidth
                val waveRightInk = adjustedBarHead + capWidth
                // Material 3 unplayed track left ink edge with gapSize=0 = (adjustedBarHead + strokePx) - capWidth
                val trackLeftInk = adjustedBarHead + strokePx - capWidth

                // Zero gap between wave and track seams
                assertEquals(waveRightInk, trackLeftInk, 0.01f)
                // Both seams land strictly inside the vertical pill thumb (zero protrusion past right edge!)
                assertTrue(
                    "Wave ink ($waveRightInk) must not protrude past thumb right (${thumbX + halfThumb})",
                    waveRightInk <= thumbX + halfThumb,
                )
                assertTrue(
                    "Track ink ($trackLeftInk) must meet thumb inside [${thumbX - halfThumb}, ${thumbX + halfThumb}]",
                    trackLeftInk in (thumbX - halfThumb)..(thumbX + halfThumb),
                )
            }
        }
    }

    @Test
    fun dashedSegmentsStayStationaryOnGridAndNeverLeaveWideGapAfterMarker() {
        val widthPx = 900f
        val dashW = 19.5f
        val dashGap = 10.5f
        val step = dashW + dashGap
        val minSeg = 3.6f

        for (i in 0..300) {
            val markerRight = widthPx * (i / 300f)
            val segments = SeekBarGeometry.computeDashedSegments(
                unplayedStartX = markerRight,
                widthPx = widthPx,
                dashWidthPx = dashW,
                dashGapPx = dashGap,
                minSegmentWidthPx = minSeg,
            )
            if (widthPx - markerRight > step) {
                assertTrue("Expected segments when space remains", segments.isNotEmpty())
                val firstGap = segments.first().left - markerRight
                // Gap from marker to first dash never exceeds normal dashGap + minSeg (no huge hole!)
                assertTrue(
                    "First gap ($firstGap) exceeded dashGap + minSeg (${dashGap + minSeg}) at markerRight=$markerRight",
                    firstGap in 0f..(dashGap + minSeg + 0.01f),
                )
                // Every interior segment's right edge stays locked to the fixed grid (zero crawling!)
                for (seg in segments.dropLast(1)) {
                    val gridRemainder = (seg.right - dashW) % step
                    assertTrue(
                        "Segment right edge ${seg.right} drifted off grid (rem=$gridRemainder)",
                        abs(gridRemainder) < 0.01f || abs(gridRemainder - step) < 0.01f,
                    )
                }
            }
        }
    }

    @Test
    fun dottedCentersMaintainTightClearanceAfterArrowWithoutCrawling() {
        val widthPx = 900f
        val dotR = 5f
        val dotStep = 16.8f
        val minClearance = 4.2f

        for (i in 0..250) {
            val tipRight = widthPx * (i / 250f)
            val centers = SeekBarGeometry.computeDottedCenters(
                tipRightEdgeX = tipRight,
                widthPx = widthPx,
                dotRadiusPx = dotR,
                dotStepPx = dotStep,
                minClearancePx = minClearance,
            )
            if (widthPx - tipRight > dotStep + dotR * 2 + minClearance) {
                assertTrue(centers.isNotEmpty())
                val firstLeftEdge = centers.first() - dotR
                val gap = firstLeftEdge - tipRight
                assertTrue(
                    "Dot gap ($gap) must stay in [$minClearance, ${minClearance + dotStep}]",
                    gap >= minClearance - 0.01f && gap <= minClearance + dotStep + 0.01f,
                )
            }
        }
    }

    @Test
    fun continuousWavePhaseNeverSnapsOnPauseOrResume() {
        val omega = (2.0 * PI / 2.6).toFloat()
        var phase = 2.75f

        // Playing frame advance is small and monotonic
        val afterPlayStep = SeekBarGeometry.advanceContinuousWavePhase(phase, 0.016f, omega, amplitudeFactor = 1f)
        assertTrue(afterPlayStep > phase && afterPlayStep - phase < 0.1f)
        phase = afterPlayStep

        // Decaying toward pause slows down cleanly without snapping to 0
        val afterHalfFlatten = SeekBarGeometry.advanceContinuousWavePhase(phase, 0.016f, omega, amplitudeFactor = 0.5f)
        assertTrue(afterHalfFlatten > phase && afterHalfFlatten - phase < 0.08f)
        phase = afterHalfFlatten

        // Fully flat (paused) holds exact phase (does NOT jump back to 0!)
        val afterFlat = SeekBarGeometry.advanceContinuousWavePhase(phase, 0.016f, omega, amplitudeFactor = 0f)
        assertEquals(phase, afterFlat, 1e-6f)
    }
}
