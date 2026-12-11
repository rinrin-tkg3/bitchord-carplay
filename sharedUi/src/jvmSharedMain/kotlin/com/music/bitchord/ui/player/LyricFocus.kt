package com.music.bitchord.ui.player

import com.music.bitchord.data.lyrics.LyricLine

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

private const val OVERLAP_HANDOVER_MS = 450L
private const val SCROLL_ANIM_MIN_MS = 280
private const val SCROLL_ANIM_MAX_MS = 400
