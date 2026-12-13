package com.music.bitchord

import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.ui.player.LYRIC_STRIP_FONT_SCALE_DEFAULT
import com.music.bitchord.ui.player.LYRIC_STRIP_FONT_SCALE_MAX
import com.music.bitchord.ui.player.LYRIC_STRIP_FONT_SCALE_MIN
import com.music.bitchord.ui.player.activeLyricRows
import com.music.bitchord.ui.player.clampLyricStripFontScale
import com.music.bitchord.ui.player.lyricStripMetrics
import com.music.bitchord.ui.player.nextStripLyricText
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

    @Test fun syncedScrollFocusLineAnticipatesNonOverlappingAndHoldsOverlappingUntilFinished() {
        val plain = listOf(
            LyricLine(1_000, "first"),
            LyricLine(4_000, "second"),
            LyricLine(7_000, "third"),
        )
        // Non-overlapping plain LRC: 600ms before "second" starts, a 650ms lead shifts focus to row 1.
        assertEquals(1, syncedScrollFocusLine(plain, positionMs = 3_400, leadMs = 650))

        // Overlapping vocals: stay on row 0 until row 0 finishes singing at 4_000ms, even with 3 overlapping rows.
        assertEquals(0, syncedScrollFocusLine(overlap, positionMs = 1_800, leadMs = 650))
        assertEquals(0, syncedScrollFocusLine(overlap, positionMs = 3_200, leadMs = 650))
        assertEquals(0, syncedScrollFocusLine(overlap, positionMs = 3_950, leadMs = 650))
        // Once row 0 finishes singing (4_000ms), scroll advances to row 1 and holds row 1 until 5_000ms.
        assertEquals(1, syncedScrollFocusLine(overlap, positionMs = 4_000, leadMs = 650))
        assertEquals(1, syncedScrollFocusLine(overlap, positionMs = 4_900, leadMs = 650))
        assertEquals(2, syncedScrollFocusLine(overlap, positionMs = 5_000, leadMs = 650))

        // Overlapping lead + backing chorus: hold row 0 until its backing vocal finishes at 3_800ms.
        val trailingBacking = listOf(
            LyricLine(
                1_000, "lead", sungUntilMs = 1_900,
                background = LyricLine(1_500, "echo", sungUntilMs = 3_800),
            ),
            LyricLine(2_000, "next", sungUntilMs = 4_500),
        )
        assertEquals(0, syncedScrollFocusLine(trailingBacking, positionMs = 2_500, leadMs = 650))
        assertEquals(0, syncedScrollFocusLine(trailingBacking, positionMs = 3_750, leadMs = 650))
        assertEquals(1, syncedScrollFocusLine(trailingBacking, positionMs = 3_800, leadMs = 650))

        // Fast back-to-back word-synced lines (e.g. Movin'On(Movin'On) -> next line 50ms later):
        // never scroll past the active line while it is still being sung, even when leadMs crosses
        // into the next line. Once it finishes singing, advance immediately.
        val fastBackToBack = listOf(
            LyricLine(12_000, "Movin'On(Movin'On)", sungUntilMs = 14_200),
            LyricLine(14_250, "Next line right after", sungUntilMs = 16_000),
            LyricLine(18_000, "After pause", sungUntilMs = 20_000),
        )
        assertEquals(0, syncedScrollFocusLine(fastBackToBack, positionMs = 13_650, leadMs = 650))
        assertEquals(0, syncedScrollFocusLine(fastBackToBack, positionMs = 14_199, leadMs = 650))
        assertEquals(1, syncedScrollFocusLine(fastBackToBack, positionMs = 14_200, leadMs = 650))
        // After row 1 finishes singing (16_000) with a 2s pause before row 2 (18_000),
        // anticipation still kicks in 650ms before row 2 starts.
        assertEquals(1, syncedScrollFocusLine(fastBackToBack, positionMs = 17_000, leadMs = 650))
        assertEquals(2, syncedScrollFocusLine(fastBackToBack, positionMs = 17_400, leadMs = 650))

        // Still-singing line followed by an instrumental gap: do not jump onto the gap before singing ends.
        val beforeGap = listOf(
            LyricLine(1_000, "verse", sungUntilMs = 4_000),
            LyricLine(4_000, ""),
            LyricLine(10_000, "chorus", sungUntilMs = 13_000),
        )
        assertEquals(0, syncedScrollFocusLine(beforeGap, positionMs = 3_700, leadMs = 650))
        assertEquals(1, syncedScrollFocusLine(beforeGap, positionMs = 4_000, leadMs = 650))

        // Scroll duration stays briskly shorter than the lead so the line settles before onset.
        val lead = 700L
        assertTrue(syncedScrollDurationMs(lead) < lead)
    }

    @Test fun nextStripLyricTextResolvesUpcomingLineForSyncedAndUnsyncedTracks() {
        val synced = listOf(
            LyricLine(0, ""),
            LyricLine(5_000, "First sung line"),
            LyricLine(9_000, ""),
            LyricLine(14_000, "After interlude"),
            LyricLine(18_000, "Final line"),
        )
        // Before first vocal (intro -1 or opening gap 0) previews the first sung line.
        assertEquals("First sung line", nextStripLyricText(synced, currentIndex = -1, isSynced = true))
        assertEquals("First sung line", nextStripLyricText(synced, currentIndex = 0, isSynced = true))
        // Skips instrumental gap line and previews the next vocal line.
        assertEquals("After interlude", nextStripLyricText(synced, currentIndex = 1, isSynced = true))
        assertEquals("After interlude", nextStripLyricText(synced, currentIndex = 2, isSynced = true))
        assertEquals("Final line", nextStripLyricText(synced, currentIndex = 3, isSynced = true))
        // Final line has no following lyric.
        assertEquals("", nextStripLyricText(synced, currentIndex = 4, isSynced = true))

        val unsynced = listOf(
            LyricLine(0, "[Verse 1]"),
            LyricLine(0, "Opening line"),
            LyricLine(0, ""),
            LyricLine(0, "[Chorus]"),
            LyricLine(0, "Chorus hook"),
            LyricLine(0, "Closing line"),
        )
        // Skips blank and [Chorus] section header.
        assertEquals("Chorus hook", nextStripLyricText(unsynced, currentIndex = 1, isSynced = false))
        assertEquals("Closing line", nextStripLyricText(unsynced, currentIndex = 4, isSynced = false))
        assertEquals("", nextStripLyricText(unsynced, currentIndex = 5, isSynced = false))
    }

    @Test fun lyricStripMetricsClampsScaleAndScalesMonotonicallyWithoutClipping() {
        assertEquals(LYRIC_STRIP_FONT_SCALE_MIN, clampLyricStripFontScale(0.2f), 1e-4f)
        assertEquals(LYRIC_STRIP_FONT_SCALE_MAX, clampLyricStripFontScale(3.5f), 1e-4f)
        assertEquals(LYRIC_STRIP_FONT_SCALE_DEFAULT, clampLyricStripFontScale(1.0f), 1e-4f)

        val small = lyricStripMetrics(fontScale = LYRIC_STRIP_FONT_SCALE_MIN, showNextLine = true)
        val normal = lyricStripMetrics(fontScale = LYRIC_STRIP_FONT_SCALE_DEFAULT, showNextLine = true)
        val large = lyricStripMetrics(fontScale = LYRIC_STRIP_FONT_SCALE_MAX, showNextLine = true)

        assertTrue(small.primaryFontSp < normal.primaryFontSp)
        assertTrue(normal.primaryFontSp < large.primaryFontSp)
        assertTrue(small.nextFontSp < normal.nextFontSp)
        assertTrue(normal.nextFontSp < large.nextFontSp)
        assertTrue(small.lineGapDp < large.lineGapDp)

        for (m in listOf(small, normal, large)) {
            assertTrue("primary line height must exceed font size", m.primaryLineHeightSp > m.primaryFontSp)
            assertTrue("backing line height must exceed font size", m.backingLineHeightSp > m.backingFontSp)
            assertTrue("next line height must exceed font size", m.nextLineHeightSp > m.nextFontSp)
            assertTrue("primary text must remain larger than backing line", m.primaryFontSp > m.backingFontSp)
            assertTrue("primary text must remain larger than next line", m.primaryFontSp > m.nextFontSp)
            assertTrue("note icon clamped to safe range", m.noteIconDp in 13f..22f)
            assertTrue("chevron icon clamped to safe range", m.chevronIconDp in 12f..18f)
            assertTrue("gap dot size clamped to safe range", m.gapDotSizeDp in 6.5f..13.5f)
            assertTrue("gap dot gap clamped to safe range", m.gapDotGapDp in 3f..6f)
        }
    }
}
