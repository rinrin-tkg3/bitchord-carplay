package com.music.bitchord.ui.player

import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.advanceSingableLines

/** Keep every unfinished vocal visible, including overlaps spanning more than two rows. */
internal fun activeLyricRows(lines: List<LyricLine>, positionMs: Long): List<Int> {
    val latest = lines.indexOfLast { it.timeMs <= positionMs }
    if (latest < 0) return emptyList()
    return (0..latest).filter { index ->
        val line = lines[index]
        index == latest || (!line.isGap &&
            (line.hasKnownEnd || line.background?.hasKnownEnd == true) &&
            line.timeMs <= positionMs && positionMs < line.endMs)
    }
}

/**
 * Picks the scroll anchor row for synced lyrics.
 *
 * When the earliest currently sung row overlaps a later row (i.e. the next
 * vocal starts before this row finishes singing), hold focus on this row until
 * it finishes completely so the reader isn't scrolled past unfinished words.
 * For non-overlapping rows, anticipate by [leadMs] so the incoming line settles
 * in place before vocal onset (without prematurely leaving a still-singing row
 * for an instrumental gap).
 */
internal fun syncedScrollFocusLine(
    lines: List<LyricLine>,
    positionMs: Long,
    leadMs: Long,
): Int {
    val currentRows = activeLyricRows(lines, positionMs)
    val firstCurrent = currentRows.firstOrNull()
    val stillSingingCurrent = if (firstCurrent != null) {
        val line = lines[firstCurrent]
        val hasEnd = line.hasKnownEnd || line.background?.hasKnownEnd == true
        !line.isGap && hasEnd && positionMs < line.endMs
    } else {
        false
    }
    if (firstCurrent != null && stillSingingCurrent) {
        val line = lines[firstCurrent]
        val nextSung = ((firstCurrent + 1) until lines.size)
            .firstOrNull { !lines[it].isGap }
            ?.let { lines[it] }
        val overlapsNext = nextSung != null && nextSung.timeMs < line.endMs
        if (overlapsNext || currentRows.size >= 2) {
            return firstCurrent
        }
    }

    val leadPos = positionMs + leadMs.coerceAtLeast(0L)
    val leadRows = activeLyricRows(lines, leadPos)
    if (leadRows.isEmpty()) return firstCurrent ?: -1

    val leadFirst = leadRows.first()
    // Don't leave a still-singing line early just to land on an instrumental gap.
    if (firstCurrent != null && stillSingingCurrent && lines[leadFirst].isGap) {
        return firstCurrent
    }
    return leadFirst
}

/**
 * Scroll animation duration decoupled from [leadMs]: finishes settling before
 * the upcoming vocal onset so the reader sees the incoming line already in place.
 */
internal fun syncedScrollDurationMs(leadMs: Long): Int =
    (leadMs * 0.55).toInt().coerceIn(SCROLL_ANIM_MIN_MS, SCROLL_ANIM_MAX_MS)

/**
 * Resolves the next upcoming singable lyric line to show as the secondary line
 * in the inline strip above the seek bar.
 *
 * - For synced lyrics: returns the first non-gap, non-blank line strictly after
 *   [currentIndex] (so intros and instrumental breaks preview the first incoming vocal).
 * - For unsynced lyrics: advances by one singable line via [advanceSingableLines],
 *   skipping blank spacers and section headers, returning empty on the final line.
 */
internal fun nextStripLyricText(
    lines: List<LyricLine>,
    currentIndex: Int,
    isSynced: Boolean,
): String {
    if (lines.isEmpty()) return ""
    if (isSynced) {
        val start = (currentIndex + 1).coerceAtLeast(0)
        for (i in start until lines.size) {
            val line = lines[i]
            val trimmed = line.text.trim()
            if (!line.isGap && trimmed.isNotEmpty()) return trimmed
        }
        return ""
    }
    if (currentIndex < 0) return ""
    val nextIdx = advanceSingableLines(lines, currentIndex, delta = 1)
    return if (nextIdx > currentIndex && nextIdx in lines.indices) {
        lines[nextIdx].text.trim()
    } else {
        ""
    }
}

const val LYRIC_STRIP_FONT_SCALE_MIN = 0.75f
const val LYRIC_STRIP_FONT_SCALE_MAX = 1.75f
const val LYRIC_STRIP_FONT_SCALE_DEFAULT = 1.0f

fun clampLyricStripFontScale(scale: Float): Float =
    scale.coerceIn(LYRIC_STRIP_FONT_SCALE_MIN, LYRIC_STRIP_FONT_SCALE_MAX)

/**
 * Scaled typography and spacing metrics for the inline lyric strip above the
 * seek bar, computed cleanly from a user-chosen [fontScale] (`0.75f..1.75f`).
 */
data class LyricStripMetrics(
    val scale: Float,
    val primaryFontSp: Float,
    val primaryLineHeightSp: Float,
    val backingFontSp: Float,
    val backingLineHeightSp: Float,
    val nextFontSp: Float,
    val nextLineHeightSp: Float,
    val lineGapDp: Float,
    val verticalPaddingDp: Float,
    val noteIconDp: Float,
    val chevronIconDp: Float,
    val gapDotSizeDp: Float,
    val gapDotGapDp: Float,
    val slotExtraHeadroomDp: Float,
)

fun lyricStripMetrics(fontScale: Float, showNextLine: Boolean): LyricStripMetrics {
    val s = clampLyricStripFontScale(fontScale)
    val primaryFont = 16f * s
    val primaryLineHeight = 21f * s
    val backingFont = 13.5f * s
    val backingLineHeight = 17.5f * s
    val nextFont = 13f * s
    val nextLineHeight = 17.5f * s
    val lineGap = 2.5f * s
    val verticalPadding = if (showNextLine) 3f else 4f
    val noteIcon = (16f * s).coerceIn(13f, 22f)
    val chevronIcon = (14f * (0.72f + 0.28f * s)).coerceIn(12f, 18f)
    val gapDotSize = (8f * s).coerceIn(6.5f, 13.5f)
    val gapDotGap = (3.5f * s).coerceIn(3f, 6f)
    return LyricStripMetrics(
        scale = s,
        primaryFontSp = primaryFont,
        primaryLineHeightSp = primaryLineHeight,
        backingFontSp = backingFont,
        backingLineHeightSp = backingLineHeight,
        nextFontSp = nextFont,
        nextLineHeightSp = nextLineHeight,
        lineGapDp = lineGap,
        verticalPaddingDp = verticalPadding,
        noteIconDp = noteIcon,
        chevronIconDp = chevronIcon,
        gapDotSizeDp = gapDotSize,
        gapDotGapDp = gapDotGap,
        slotExtraHeadroomDp = 4f,
    )
}

private const val SCROLL_ANIM_MIN_MS = 280
private const val SCROLL_ANIM_MAX_MS = 400
