package com.music.bitchord

import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.ui.player.activeLyricRows
import com.music.bitchord.ui.player.syncedScrollDurationMs
import com.music.bitchord.ui.player.syncedScrollFocusLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricFocusTest {
    private val overlap = listOf(
        LyricLine(1_000, "upper", sungUntilMs = 4_000),
        LyricLine(2_000, "middle", sungUntilMs = 5_000),
        LyricLine(3_000, "lower", sungUntilMs = 6_000),
    )

    @Test fun upperLineKeepsAnchorAcrossThreeOverlappingVocals() {
        assertEquals(listOf(0, 1, 2), activeLyricRows(overlap, 3_500))
    }

    @Test fun anchorAdvancesExactlyWhenUpperVocalEnds() {
        assertEquals(listOf(1, 2), activeLyricRows(overlap, 4_000))
        assertEquals(listOf(2), activeLyricRows(overlap, 5_000))
    }

    @Test fun finishedMiddleRowDoesNotCutOffLongUpperVocal() {
        val lines = overlap.toMutableList()
        lines[1] = lines[1].copy(sungUntilMs = 2_900)
        assertEquals(listOf(0, 2), activeLyricRows(lines, 3_500))
    }

    @Test fun backgroundVocalKeepsItsParentRowAnchored() {
        val lines = listOf(
            LyricLine(1_000, "lead", sungUntilMs = 1_900,
                background = LyricLine(1_500, "echo", sungUntilMs = 3_000)),
            LyricLine(2_000, "next", sungUntilMs = 4_000),
        )
        assertEquals(listOf(0, 1), activeLyricRows(lines, 2_500))
        assertEquals(listOf(1), activeLyricRows(lines, 3_000))
    }

    @Test fun plainLrcAdvancesWithoutInventingAnOverlap() {
        val lines = overlap.map { it.copy(sungUntilMs = null) }
        assertEquals(listOf(1), activeLyricRows(lines, 2_500))
    }

    @Test fun backwardSeekRecomputesTheAnchor() {
        assertEquals(listOf(2), activeLyricRows(overlap, 5_500))
        assertEquals(listOf(0), activeLyricRows(overlap, 1_500))
        assertEquals(emptyList<Int>(), activeLyricRows(overlap, 500))
    }

    @Test fun syncedScrollFocusLineAnticipatesNextLineAndReleasesTrailingOverlap() {
        val plain = listOf(
            LyricLine(1_000, "first"),
            LyricLine(4_000, "second"),
            LyricLine(7_000, "third"),
        )
        // 600ms before "second" starts, a 650ms lead already shifts focus to row 1.
        assertEquals(1, syncedScrollFocusLine(plain, positionMs = 3_400, leadMs = 650))

        // When 3 vocals overlap, scroll focus advances past row 0 so the newer active lines stay visible.
        assertEquals(1, syncedScrollFocusLine(overlap, positionMs = 3_200, leadMs = 300))

        // Once row 0's lead vocal finishes and only its backing echo trails behind row 1, focus moves to row 1.
        val trailingBacking = listOf(
            LyricLine(
                1_000, "lead", sungUntilMs = 1_900,
                background = LyricLine(1_500, "echo", sungUntilMs = 3_800),
            ),
            LyricLine(2_000, "next", sungUntilMs = 4_500),
        )
        assertEquals(1, syncedScrollFocusLine(trailingBacking, positionMs = 2_100, leadMs = 650))

        // Scroll duration stays briskly shorter than the lead so the line settles before onset.
        val lead = 700L
        assertTrue(syncedScrollDurationMs(lead) < lead)
    }
}
