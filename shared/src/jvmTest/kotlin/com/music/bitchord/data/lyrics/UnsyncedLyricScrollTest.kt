package com.music.bitchord.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnsyncedLyricScrollTest {

    @Test
    fun `parseDurationTextMs parses mm ss and hh mm ss`() {
        assertEquals(222_000L, parseDurationTextMs("3:42"))
        assertEquals(3_735_000L, parseDurationTextMs("1:02:15"))
        assertEquals(0L, parseDurationTextMs(null))
        assertEquals(0L, parseDurationTextMs(""))
        assertEquals(0L, parseDurationTextMs("invalid"))
    }

    @Test
    fun `estimateUnsyncedLineIndex respects intro outro margins and skips headers and blanks`() {
        val lines = listOf(
            LyricLine(0L, "[Verse 1]"),
            LyricLine(0L, "First opening line of the song"),
            LyricLine(0L, "Second line with melody"),
            LyricLine(0L, ""),
            LyricLine(0L, "[Chorus]"),
            LyricLine(0L, "Big chorus line repeated here"),
            LyricLine(0L, "Final closing lyric"),
        )
        val durationMs = 180_000L

        assertFalse(isLyricsSynced(lines))
        // During intro (<= 14.4s), stays on first singable line (index 1, skipping [Verse 1]).
        assertEquals(1, estimateUnsyncedLineIndex(lines, 0L, durationMs))
        assertEquals(1, estimateUnsyncedLineIndex(lines, 10_000L, durationMs))

        // Mid-song advances into middle lines and never lands on blank or [Chorus].
        val midIndex = estimateUnsyncedLineIndex(lines, 95_000L, durationMs)
        assertTrue(midIndex in 2..5, "Expected middle singable index, got $midIndex")
        assertTrue(isSingableLyricLine(lines[midIndex]))

        // Near outro (>= 167.4s), rests on final singable line.
        assertEquals(6, estimateUnsyncedLineIndex(lines, 175_000L, durationMs))
        assertEquals(6, estimateUnsyncedLineIndex(lines, 180_000L, durationMs))
    }

    @Test
    fun `estimateUnsyncedLineIndex progresses monotonically across track`() {
        val lines = (1..20).map { i -> LyricLine(0L, "Lyric line number $i with steady length") }
        val durationMs = 200_000L
        var previous = -1
        for (sec in 0..200 step 10) {
            val idx = estimateUnsyncedLineIndex(lines, sec * 1_000L, durationMs)
            assertTrue(idx >= previous, "Expected monotonic index at ${sec}s: $idx < $previous")
            previous = idx
        }
        assertEquals(lines.lastIndex, previous)
    }

    @Test
    fun `currentAndNextLyricLines handles synced intro, active lines, instrumental gaps, and final line`() {
        val lines = listOf(
            LyricLine(10_000L, "Opening line"),
            LyricLine(15_000L, ""),
            LyricLine(22_000L, "Second verse"),
            LyricLine(30_000L, "Final line"),
        )

        // Intro before first timestamp -> instrumental flag with upcoming preview.
        val intro = currentAndNextLyricLines(lines, 4_000L, 60_000L)
        assertNotNull(intro)
        assertTrue(intro.isInstrumental)
        assertEquals("", intro.current)
        assertEquals("Opening line", intro.next)

        // First active line skips blank gap when previewing next line.
        val first = currentAndNextLyricLines(lines, 11_000L, 60_000L)
        assertNotNull(first)
        assertFalse(first.isInstrumental)
        assertEquals("Opening line", first.current)
        assertEquals("Second verse", first.next)

        // Instrumental gap returns empty current and upcoming second verse.
        val gap = currentAndNextLyricLines(lines, 18_000L, 60_000L)
        assertNotNull(gap)
        assertTrue(gap.isInstrumental)
        assertEquals("", gap.current)
        assertEquals("Second verse", gap.next)

        // Final line has empty next.
        val last = currentAndNextLyricLines(lines, 35_000L, 60_000L)
        assertNotNull(last)
        assertEquals("Final line", last.current)
        assertEquals("", last.next)
    }

    @Test
    fun `currentAndNextLyricLines supports unsynced lyrics`() {
        val lines = listOf(
            LyricLine(0L, "[Verse]"),
            LyricLine(0L, "Line one"),
            LyricLine(0L, "Line two"),
            LyricLine(0L, "Line three"),
        )
        val start = currentAndNextLyricLines(lines, 2_000L, 120_000L)
        assertNotNull(start)
        assertFalse(start.isSynced)
        assertFalse(start.isInstrumental)
        assertEquals("Line one", start.current)
        assertEquals("Line two", start.next)

        assertNull(currentAndNextLyricLines(emptyList(), 0L, 120_000L))
    }
}
