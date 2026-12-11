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

    @Test
    fun `normalizeLyricForMatch folds katakana, strips prolonged mark, and folds full width characters`() {
        assertEquals("めろでぃabc123", normalizeLyricForMatch("メロディー ＡＢＣ 123!!"))
    }

    @Test
    fun `matchTranscribedTextToLyricLine locks onto imperfect vocal transcription and picks nearest chorus`() {
        val lines = listOf(
            LyricLine(0L, "[Verse 1]"),
            LyricLine(0L, "夜明けの街を一人歩いてた"),
            LyricLine(0L, "君の名前を呼んでみたんだ"),
            LyricLine(0L, "届かない声だけが響くよ"),
            LyricLine(0L, "[Verse 2]"),
            LyricLine(0L, "季節が巡り風が冷たくて"),
            LyricLine(0L, "君の名前を呼んでみたんだ"),
            LyricLine(0L, "また明日ねと笑った記憶"),
        )

        // Approximate katakana/hiragana transcription without kanji near Verse 1 -> picks index 2
        val firstChorus = matchTranscribedTextToLyricLine(
            lines = lines,
            heardText = "きみのなまえをよんでみた",
            suggestedIndex = 2,
            expectedLineIndex = 2,
        )
        assertNotNull(firstChorus)
        assertEquals(2, firstChorus.lineIndex)

        // Same repeated chorus later in song (expectedLineIndex = 6) -> picks index 6
        val secondChorus = matchTranscribedTextToLyricLine(
            lines = lines,
            heardText = "君の名前を呼んでみた",
            suggestedIndex = null,
            expectedLineIndex = 6,
        )
        assertNotNull(secondChorus)
        assertEquals(6, secondChorus.lineIndex)
    }

    @Test
    fun `estimateUnsyncedLineIndexWithAnchors interpolates between anchors and merges monotonically`() {
        val lines = (0..10).map { i -> LyricLine(0L, "Line number $i of the song") }
        val anchors = mergeUnsyncedAnchors(
            listOf(UnsyncedLyricAnchor(lineIndex = 2, positionMs = 30_000L)),
            UnsyncedLyricAnchor(lineIndex = 6, positionMs = 70_000L),
        )
        assertEquals(2, anchors.size)
        // Midpoint between (line 2 @ 30s) and (line 6 @ 70s) should land around line 4.
        val mid = estimateUnsyncedLineIndexWithAnchors(lines, 50_000L, 180_000L, anchors)
        assertTrue(mid in 3..5, "Expected interpolated line 3..5, got $mid")

        // Adding (line=1 @ 60s) conflicts with earlier (line=2 @ 30s) but remains monotonic before (line=6 @ 70s).
        val merged = mergeUnsyncedAnchors(anchors, UnsyncedLyricAnchor(lineIndex = 1, positionMs = 60_000L))
        assertEquals(2, merged.size)
        assertEquals(1, merged[0].lineIndex)
        assertEquals(6, merged[1].lineIndex)

        // Adding (line=8 @ 50s) conflicts with later (line=6 @ 70s) and supersedes it cleanly.
        val mergedLaterConflict = mergeUnsyncedAnchors(anchors, UnsyncedLyricAnchor(lineIndex = 8, positionMs = 50_000L))
        assertEquals(2, mergedLaterConflict.size)
        assertEquals(2, mergedLaterConflict[0].lineIndex)
        assertEquals(8, mergedLaterConflict[1].lineIndex)
    }

    @Test
    fun `advanceSingableLines skips blank spacers and section headers in both directions`() {
        val lines = listOf(
            LyricLine(0L, "[Intro]"),
            LyricLine(0L, "First verse line"),
            LyricLine(0L, ""),
            LyricLine(0L, "[Chorus]"),
            LyricLine(0L, "Chorus line one"),
            LyricLine(0L, "Chorus line two"),
        )
        assertEquals(4, advanceSingableLines(lines, fromIndex = 1, delta = 1))
        assertEquals(5, advanceSingableLines(lines, fromIndex = 1, delta = 2))
        assertEquals(5, advanceSingableLines(lines, fromIndex = 1, delta = 99))
        assertEquals(1, advanceSingableLines(lines, fromIndex = 4, delta = -1))
        assertEquals(1, advanceSingableLines(lines, fromIndex = 4, delta = -10))
    }

    @Test
    fun `anticipatory lead advances synced widget previews and unsynced anchor tracking proactively`() {
        val synced = listOf(
            LyricLine(10_000L, "Line A"),
            LyricLine(14_000L, "Line B"),
            LyricLine(18_000L, "Line C"),
        )
        // 250ms before Line B starts: without lead still on Line A; with 350ms widget lead transitions to Line B.
        val noLead = currentAndNextLyricLines(synced, positionMs = 13_750L, durationMs = 60_000L)
        assertEquals("Line A", noLead?.current)
        val withLead = currentAndNextLyricLines(
            synced,
            positionMs = 13_750L,
            durationMs = 60_000L,
            syncedLeadMs = 350L,
        )
        assertEquals("Line B", withLead?.current)
        assertEquals("Line C", withLead?.next)

        // Unsynced leadMs shifts anchor extrapolation forward so scrolling never falls behind.
        val unsynced = (0..12).map { i -> LyricLine(0L, "Unsynced lyric line $i") }
        val anchors = listOf(UnsyncedLyricAnchor(lineIndex = 2, positionMs = 20_000L))
        val atZeroLead = estimateUnsyncedLineIndexWithAnchors(unsynced, 20_500L, 120_000L, anchors, leadMs = 0L)
        val atProactiveLead = estimateUnsyncedLineIndexWithAnchors(unsynced, 20_500L, 120_000L, anchors, leadMs = 4_500L)
        assertTrue(
            atProactiveLead >= atZeroLead,
            "Expected proactive lead ($atProactiveLead) >= zero lead ($atZeroLead)",
        )
    }
}
