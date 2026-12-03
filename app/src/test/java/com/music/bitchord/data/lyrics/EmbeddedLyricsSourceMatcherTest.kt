package com.music.bitchord.data.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedLyricsSourceMatcherTest {

    @Test
    fun `exact synced match beats shifted provider`() {
        val embedded = listOf(
            LyricLine(1_000L, "Hello world!"),
            LyricLine(5_000L, "Second line of the song"),
            LyricLine(9_200L, "Final chorus line"),
        )
        val exact = LyricsRepository.Result(
            source = LyricsSource.LRCLIB,
            lines = listOf(
                LyricLine(1_050L, "Hello world"),
                LyricLine(5_020L, "Second line of the song"),
                LyricLine(9_210L, "Final chorus line"),
            ),
        )
        val shifted = LyricsRepository.Result(
            source = LyricsSource.KUGOU,
            lines = listOf(
                LyricLine(3_500L, "Hello world"),
                LyricLine(7_800L, "Second line of the song"),
                LyricLine(12_100L, "Final chorus line"),
            ),
        )

        val exactScore = EmbeddedLyricsSourceMatcher.score(embedded, exact.lines)
        val shiftedScore = EmbeddedLyricsSourceMatcher.score(embedded, shifted.lines)
        assertTrue("Expected exactScore >= EXACT_MATCH_THRESHOLD, got $exactScore", exactScore >= EmbeddedLyricsSourceMatcher.EXACT_MATCH_THRESHOLD)
        assertTrue("Expected exactScore > shiftedScore ($exactScore vs $shiftedScore)", exactScore > shiftedScore)
        assertEquals(
            LyricsSource.LRCLIB,
            EmbeddedLyricsSourceMatcher.bestMatchAmong(embedded, listOf(shifted, exact))?.source,
        )
    }

    @Test
    fun `word-synced embedded lyrics reject line-only providers`() {
        val embedded = listOf(
            LyricLine(
                timeMs = 1_000L,
                text = "two words",
                words = listOf(
                    LyricWord(1_000L, 1_400L, "two"),
                    LyricWord(1_400L, 2_000L, "words"),
                ),
            ),
        )
        val lineOnly = LyricsRepository.Result(
            source = LyricsSource.LRCLIB,
            lines = listOf(LyricLine(1_000L, "two words")),
        )
        val wordSynced = LyricsRepository.Result(
            source = LyricsSource.PETIT_LYRICS,
            lines = embedded,
        )

        assertEquals(0.0, EmbeddedLyricsSourceMatcher.score(embedded, lineOnly.lines), 1e-9)
        assertEquals(
            LyricsSource.PETIT_LYRICS,
            EmbeddedLyricsSourceMatcher.bestMatchAmong(embedded, listOf(lineOnly, wordSynced))?.source,
        )
    }

    @Test
    fun `unrelated lyrics return null rather than guessing`() {
        val embedded = listOf(
            LyricLine(1_000L, "Completely different song"),
            LyricLine(4_000L, "No overlap here"),
        )
        val other = LyricsRepository.Result(
            source = LyricsSource.LRCLIB,
            lines = listOf(
                LyricLine(1_000L, "Something else entirely"),
                LyricLine(4_000L, "Different words altogether"),
            ),
        )

        assertNull(EmbeddedLyricsSourceMatcher.bestMatchAmong(embedded, listOf(other)))
    }

    @Test
    fun `estimateDurationMs uses last line timestamp plus padding`() {
        val lines = listOf(
            LyricLine(10_000L, "first"),
            LyricLine(
                180_000L,
                "last",
                words = listOf(LyricWord(180_000L, 185_000L, "last")),
            ),
        )
        assertEquals(200_000L, EmbeddedLyricsSourceMatcher.estimateDurationMs(lines))
    }
}
