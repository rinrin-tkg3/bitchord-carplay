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
 * Picks the scroll anchor row for synced lyrics with proactive anticipation.
 *
 * Keeping the scroll pinned to an old overlapping row whose lead vocal is already
 * winding down (or across 3+ overlapping rows) pushes the currently sung row and
 * the next upcoming line down into the bottom fade or behind player controls.
 * Advancing focus to the leading active row once the earlier vocal is trailing off
 * keeps both the current line and the upcoming line cleanly visible.
 */
internal fun syncedScrollFocusLine(
    lines: List<LyricLine>,
    positionMs: Long,
    leadMs: Long,
): Int {
    val leadPos = positionMs + leadMs.coerceAtLeast(0L)
    val leadRows = activeLyricRows(lines, leadPos)
    if (leadRows.isEmpty()) return activeLyricRows(lines, positionMs).lastOrNull() ?: -1
    if (leadRows.size == 1) return leadRows[0]
    if (leadRows.size >= 3) return leadRows[leadRows.size - 2]

    val firstIdx = leadRows[0]
    val secondIdx = leadRows[1]
    val first = lines[firstIdx]
    val second = lines[secondIdx]
    val firstLeadEnd = first.sungUntilMs
    val firstLeadFinished = first.background != null &&
        firstLeadEnd != null &&
        leadPos >= firstLeadEnd
    val secondEstablished = leadPos >= second.timeMs + OVERLAP_HANDOVER_MS
    return if (firstLeadFinished || secondEstablished) secondIdx else firstIdx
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
    val nextFontSp: Float,
    val nextLineHeightSp: Float,
    val lineGapDp: Float,
    val verticalPaddingDp: Float,
    val noteIconDp: Float,
    val chevronIconDp: Float,
    val slotExtraHeadroomDp: Float,
)

fun lyricStripMetrics(fontScale: Float, showNextLine: Boolean): LyricStripMetrics {
    val s = clampLyricStripFontScale(fontScale)
    val primaryFont = 16f * s
    val primaryLineHeight = 21f * s
    val nextFont = 13f * s
    val nextLineHeight = 17.5f * s
    val lineGap = 2.5f * s
    val verticalPadding = if (showNextLine) 3f else 4f
    val noteIcon = (16f * s).coerceIn(13f, 22f)
    val chevronIcon = (14f * (0.72f + 0.28f * s)).coerceIn(12f, 18f)
    return LyricStripMetrics(
        scale = s,
        primaryFontSp = primaryFont,
        primaryLineHeightSp = primaryLineHeight,
        nextFontSp = nextFont,
        nextLineHeightSp = nextLineHeight,
        lineGapDp = lineGap,
        verticalPaddingDp = verticalPadding,
        noteIconDp = noteIcon,
        chevronIconDp = chevronIcon,
        slotExtraHeadroomDp = 4f,
    )
}

private const val OVERLAP_HANDOVER_MS = 450L
private const val SCROLL_ANIM_MIN_MS = 280
private const val SCROLL_ANIM_MAX_MS = 400
