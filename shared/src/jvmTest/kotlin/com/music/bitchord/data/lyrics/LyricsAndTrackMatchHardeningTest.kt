package com.music.bitchord.data.lyrics

import com.music.bitchord.data.ai.SmartMatchVerifier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.QueueBuilder
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LyricsAndTrackMatchHardeningTest {

    private fun song(
        videoId: String,
        title: String,
        artist: String,
        durationText: String? = null,
    ) = Song(
        videoId = videoId,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = durationText,
        fromAutoplay = false,
    )

    @Test
    fun rejectsPetitLyricsLsdBinaryMojibake() {
        val screenshotPayload = """
            MHDROBJT,2.00  IMLRCOBJT @
            @K` X*'9 RMFA0PX[B[M)7 '<?F@"TO.;L90 V_ \N_?,++! #c
            )F+\!
        """.trimIndent()
        assertTrue(LyricsSanity.isGarbledOrBinary(screenshotPayload))
        assertFalse(
            LyricsSanity.isValidLines(
                listOf(LyricLine(timeMs = 0L, text = screenshotPayload)),
                durationMs = 184_000L,
            ),
        )
    }

    @Test
    fun acceptsCleanJapaneseLyricsAndRejectsDurationMismatchCut() {
        val validLines = (1..25).map { idx ->
            LyricLine(timeMs = idx * 8_000L, text = "クローバー♣クラブ 歌詞行 $idx")
        }
        assertTrue(LyricsSanity.isValidLines(validLines, durationMs = 215_000L))

        // Full-version lyrics (240s) on a 90s TV-size track -> rejected
        val fullOnTv = listOf(
            LyricLine(timeMs = 10_000L, text = "1番の歌詞"),
            LyricLine(timeMs = 220_000L, text = "ラスサビの歌詞"),
        )
        assertFalse(LyricsSanity.isValidLines(fullOnTv, durationMs = 90_000L))

        // Short TV-size lyrics (ending at 70s, 8 lines) on a 4:00 (240s) full track -> rejected
        val tvOnFull = (1..8).map { idx ->
            LyricLine(timeMs = idx * 8_000L, text = "TVサイズ歌詞 $idx")
        }
        assertFalse(LyricsSanity.isValidLines(tvOnFull, durationMs = 240_000L))
    }

    @Test
    fun kugouRejectsDifferentSongAndWrongEdition() {
        // Exact valid match
        val good = KuGou.matchScore(
            candTitle = "Snow halation",
            candArtist = "μ's",
            candDurationSec = 259,
            targetTitle = "Snow halation",
            targetArtist = "μ's",
            targetDurationSec = 260,
        )
        assertNotNull(good)

        // Completely different song title must be rejected
        val wrongSong = KuGou.matchScore(
            candTitle = "別の曲タイトル",
            candArtist = "μ's",
            candDurationSec = 260,
            targetTitle = "Snow halation",
            targetArtist = "μ's",
            targetDurationSec = 260,
        )
        assertNull(wrongSong)

        // Wrong edition (Solo version vs Original) must be rejected
        val wrongEdition = KuGou.matchScore(
            candTitle = "Snow halation",
            candArtist = "μ's",
            candDurationSec = 260,
            targetTitle = "Snow halation (花陽ソロバージョン)",
            targetArtist = "小泉花陽",
            targetDurationSec = 260,
        )
        assertNull(wrongEdition)

        // Short TV-size duration vs full duration must be rejected
        val wrongDur = KuGou.matchScore(
            candTitle = "Snow halation",
            candArtist = "μ's",
            candDurationSec = 90,
            targetTitle = "Snow halation",
            targetArtist = "μ's",
            targetDurationSec = 260,
        )
        assertNull(wrongDur)
    }

    @Test
    fun trackMatcherDistinguishesJapaneseMixSoloAndShortVersions() {
        val original = song(
            videoId = "orig0000001",
            title = "Wonderful Rush",
            artist = "μ's",
            durationText = "4:45",
        )
        val soloHanayo = song(
            videoId = "solo0000001",
            title = "Wonderful Rush (花陽ソロバージョン)",
            artist = "小泉花陽(CV.久保ユリカ)",
            durationText = "4:45",
        )
        val soloHonoka = song(
            videoId = "solo0000002",
            title = "Wonderful Rush (穂乃果ソロバージョン)",
            artist = "高坂穂乃果(CV.新田恵海)",
            durationText = "4:45",
        )
        val mixA = song(
            videoId = "mixA0000001",
            title = "Wonderful Rush (Heavy-Metal MIX)",
            artist = "μ's",
            durationText = "4:45",
        )
        val mixB = song(
            videoId = "mixB0000001",
            title = "Wonderful Rush (Eurobeat MIX)",
            artist = "μ's",
            durationText = "4:45",
        )
        val shortCut = song(
            videoId = "shrt0000001",
            title = "Wonderful Rush",
            artist = "μ's",
            durationText = "1:08",
        )
        val tvSize = song(
            videoId = "tvsz0000001",
            title = "Wonderful Rush (TVサイズ)",
            artist = "μ's",
            durationText = "1:30",
        )

        // Solo version MUST NOT match Original or a different character's Solo version
        assertNull(TrackMatcher.score(original, TrackMatcher.targetOf(soloHanayo), strictDuration = true))
        assertNull(TrackMatcher.score(soloHonoka, TrackMatcher.targetOf(soloHanayo), strictDuration = true))
        assertNotNull(TrackMatcher.score(soloHanayo.copy(videoId = "solo0000099"), TrackMatcher.targetOf(soloHanayo), strictDuration = true))

        // MIX MUST NOT match Original or a different MIX
        assertNull(TrackMatcher.score(original, TrackMatcher.targetOf(mixA), strictDuration = true))
        assertNull(TrackMatcher.score(mixB, TrackMatcher.targetOf(mixA), strictDuration = true))
        assertNotNull(TrackMatcher.score(mixA.copy(videoId = "mixA0000099"), TrackMatcher.targetOf(mixA), strictDuration = true))

        // 1-minute short version & TV size MUST NOT match 4:45 full version
        assertNull(TrackMatcher.score(shortCut, TrackMatcher.targetOf(original), strictDuration = true))
        assertNull(TrackMatcher.score(shortCut, TrackMatcher.targetOf(original), strictDuration = false))
        assertNull(TrackMatcher.score(tvSize, TrackMatcher.targetOf(original), strictDuration = true))
    }

    @Test
    fun queueBuilderExtendExactPreservesYtMusicOrderWithoutArtistCap() {
        val existing = listOf(
            song(videoId = "seed0000001", title = "Song 0", artist = "Artist A"),
        )
        val ytRelated = (1..5).map { i ->
            song(videoId = "yt00000000$i", title = "Song $i", artist = "Artist A")
        }
        val extended = QueueBuilder.extendExact(existing, ytRelated, limit = 10)
        assertEquals(listOf("yt000000001", "yt000000002", "yt000000003", "yt000000004", "yt000000005"), extended.map { it.videoId })

        // Deduplicates already-existing tracks while preserving remaining order
        val extendedAgain = QueueBuilder.extendExact(existing + ytRelated.take(2), ytRelated, limit = 10)
        assertEquals(listOf("yt000000003", "yt000000004", "yt000000005"), extendedAgain.map { it.videoId })
    }

    @Test
    fun smartMatchVerifierConfigReadinessAndJsonParsing() {
        val disabled = SmartMatchVerifier.Config(
            enabled = false,
            provider = SmartMatchVerifier.Provider.GEMINI,
            apiKey = "dummy-key",
        )
        assertFalse(disabled.isReady)

        val geminiNoKey = SmartMatchVerifier.Config(
            enabled = true,
            provider = SmartMatchVerifier.Provider.GEMINI,
            apiKey = "",
        )
        assertFalse(geminiNoKey.isReady)

        val geminiReady = SmartMatchVerifier.Config(
            enabled = true,
            provider = SmartMatchVerifier.Provider.GEMINI,
            apiKey = "dummy-key",
        )
        assertTrue(geminiReady.isReady)
        assertEquals("gemini-flash-lite-latest", geminiReady.model)

        val localOpenAi = SmartMatchVerifier.Config(
            enabled = true,
            provider = SmartMatchVerifier.Provider.OPENAI_COMPATIBLE,
            apiKey = "",
            baseUrl = "http://127.0.0.1:11434/v1",
            model = "gemma3",
        )
        assertTrue(localOpenAi.isReady)

        val fenced = SmartMatchVerifier.parseJsonObject(
            """
            ```json
            {"same_recording": false, "confidence": 0.95, "reason": "Solo version vs original"}
            ```
            """.trimIndent(),
        )
        assertNotNull(fenced)
        assertEquals(false, fenced["same_recording"]?.jsonPrimitive?.booleanOrNull)

        val wrapped = SmartMatchVerifier.parseJsonObject("""Answer: {"best_index": 2, "reason": "Exact match"} done""")
        assertNotNull(wrapped)
        assertEquals(2, wrapped["best_index"]?.jsonPrimitive?.intOrNull)

        assertNull(SmartMatchVerifier.parseJsonObject("not json at all"))
    }
}
