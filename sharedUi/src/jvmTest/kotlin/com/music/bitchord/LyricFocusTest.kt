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
            assertTrue("next line height must exceed font size", m.nextLineHeightSp > m.nextFontSp)
            assertTrue("primary text must remain larger than next line", m.primaryFontSp > m.nextFontSp)
            assertTrue("note icon clamped to safe range", m.noteIconDp in 13f..22f)
            assertTrue("chevron icon clamped to safe range", m.chevronIconDp in 12f..18f)
        }
    }
}
