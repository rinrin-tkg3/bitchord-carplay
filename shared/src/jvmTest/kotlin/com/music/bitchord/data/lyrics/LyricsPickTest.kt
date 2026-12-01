package com.music.bitchord.data.lyrics

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.Test

class LyricsPickTest {

    private fun result(source: LyricsSource, timeMs: Long, wordSynced: Boolean = false) =
        LyricsRepository.Result(
            source,
            listOf(
                LyricLine(
                    timeMs = timeMs,
                    text = "line",
                    words = if (wordSynced) listOf(LyricWord(timeMs, timeMs + 500L, "line")) else emptyList(),
                ),
            ),
        )

    @Test
    fun `plain lyrics found first do not shadow line-synced ones when syllable sync is preferred`() = runBlocking {
        val picked = LyricsRepository.pick(
            listOf(
                LyricsSource.YOUTUBE_MUSIC to suspend { result(LyricsSource.YOUTUBE_MUSIC, 0L) },
                LyricsSource.LRCLIB to suspend { result(LyricsSource.LRCLIB, 1_000L) },
            ),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.LRCLIB, picked?.source)
    }

    @Test
    fun `plain lyrics are still the answer when nothing is timed`() = runBlocking {
        val picked = LyricsRepository.pick(
            listOf(LyricsSource.YOUTUBE_MUSIC to suspend { result(LyricsSource.YOUTUBE_MUSIC, 0L) }),
            prioritizeSyllableSync = true,
        )

        assertEquals(LyricsSource.YOUTUBE_MUSIC, picked?.source)
    }

    @Test
    fun `pickBatched never launches later batches once an earlier batch returns a synced winner`() = runBlocking {
        val launched = mutableListOf<LyricsSource>()
        val batches = listOf(
            listOf(LyricsSource.PETIT_LYRICS, LyricsSource.LRC_RED, LyricsSource.BETTER_LYRICS),
            listOf(LyricsSource.LRCLIB, LyricsSource.MUSIXMATCH, LyricsSource.KUGOU),
            listOf(LyricsSource.GENIUS),
        )
        val picked = LyricsRepository.pickBatched(
            batches = batches,
            prioritizeSyllableSync = false,
            launchSource = { source ->
                launched += source
                async {
                    if (source == LyricsSource.PETIT_LYRICS) result(source, 1_000L) else null
                }
            },
        )

        assertEquals(LyricsSource.PETIT_LYRICS, picked?.source)
        assertFalse(LyricsSource.LRCLIB in launched)
        assertFalse(LyricsSource.MUSIXMATCH in launched)
        assertFalse(LyricsSource.KUGOU in launched)
        assertFalse(LyricsSource.GENIUS in launched)
    }

    @Test
    fun `pickBatched advances to batch 2 for word-synced lyrics and skips batch 3 once found`() = runBlocking {
        val launched = mutableListOf<LyricsSource>()
        val batches = listOf(
            listOf(LyricsSource.PETIT_LYRICS, LyricsSource.LRC_RED),
            listOf(LyricsSource.BETTER_LYRICS, LyricsSource.LYRICS_PLUS),
            listOf(LyricsSource.MUSIXMATCH, LyricsSource.KUGOU),
        )
        val picked = LyricsRepository.pickBatched(
            batches = batches,
            prioritizeSyllableSync = true,
            launchSource = { source ->
                launched += source
                async {
                    when (source) {
                        LyricsSource.PETIT_LYRICS -> result(source, 1_000L, wordSynced = false)
                        LyricsSource.BETTER_LYRICS -> result(source, 1_000L, wordSynced = true)
                        else -> null
                    }
                }
            },
        )

        assertEquals(LyricsSource.BETTER_LYRICS, picked?.source)
        assertFalse(LyricsSource.MUSIXMATCH in launched)
        assertFalse(LyricsSource.KUGOU in launched)
    }
}
