package com.music.bitchord.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetEaseLyricsTest {

    @Test
    fun parseYrcSkipsJsonMetadataStripsCreditsAndPreservesParenthesesAndWordTiming() {
        val sample = """
            {"t":0,"c":[{"tx":"作词: "},{"tx":"畑 亜貴"}]}
            {"t":1000,"c":[{"tx":"作曲: "},{"tx":"山田高弘"}]}
            [0,1000](0,1000,0)作词 : 畑 亜貴
            [12880,4630](12880,380,0)不(13260,260,0)思(13520,520,0)議(14040,160,0)だ(14200,570,0)ね
            [17650,2400](17650,400,0)Movin' (18050,400,0)On(18450,500,0)(Movin' (18950,600,0)On)
            [21000,1500](21000,400,0)心(21400,300,0)の(21700,800,0)Melody
        """.trimIndent()

        val lines = NetEaseLyrics.parseYrc(sample).filterNot { it.isGap }
        assertEquals(3, lines.size)
        assertEquals("不思議だね", lines[0].text)
        assertEquals(12_880L, lines[0].timeMs)
        assertTrue(lines[0].isWordSynced)
        assertEquals(listOf("不", "思", "議", "だ", "ね"), lines[0].words.map { it.text })

        // Parenthesized text inside YRC must remain intact.
        assertEquals("Movin' On(Movin' On)", lines[1].text)
        assertTrue(lines[1].isWordSynced)

        assertEquals("心のMelody", lines[2].text)
        assertEquals(listOf("心", "の", "Melody"), lines[2].words.map { it.text })
    }

    @Test
    fun parseLrcStripsJsonHeaderCreditsAndRejectsPureMusicNotice() {
        val lrc = """
            {"t":0,"c":[{"tx":"作词: "},{"tx":"畑 亜貴"}]}
            [00:00.00] 作词 : 畑 亜貴
            [00:01.00] 作曲 : 山田高弘
            [00:12.88]不思議だねいまの気持ち
            [00:17.65]空から降ってきたみたい
        """.trimIndent()

        val lines = NetEaseLyrics.parseLrc(lrc)!!.filterNot { it.isGap }
        assertEquals(listOf("不思議だねいまの気持ち", "空から降ってきたみたい"), lines.map { it.text })

        val instrumentalOnly = "[00:00.00]纯音乐，请欣赏"
        assertNull(NetEaseLyrics.parseLrc(instrumentalOnly))
    }

    @Test
    fun scoreAndRankRejectsFanCoversAndMatchesVoiceActorCredits() {
        val fanCover = NetEaseLyrics.SearchSong(
            id = 1807016670L,
            name = "ジングルベルがとまらない（翻自 Aqours）",
            artists = listOf(NetEaseLyrics.SearchArtist("椋笙栗Kuri")),
            durationMs = 290_037L,
        )
        val musicBoxCover = NetEaseLyrics.SearchSong(
            id = 1948278382L,
            name = "ジングルベルがとまらない (Cover)",
            artists = listOf(NetEaseLyrics.SearchArtist("オルゴールミュージック")),
            durationMs = 288_000L,
        )
        val rankedCovers = NetEaseLyrics.scoreAndRank(
            candidates = listOf(fanCover, musicBoxCover),
            targetTitle = "ジングルベルがとまらない",
            artistTokens = NetEaseLyrics.extractArtistTokens("Aqours"),
            durationMs = 288_000L,
            album = null,
        )
        assertTrue(rankedCovers.isEmpty())

        val cvSong = NetEaseLyrics.SearchSong(
            id = 2723411964L,
            name = "まみむめMotor Girl",
            artists = listOf(NetEaseLyrics.SearchArtist("田中ちえ美")),
            durationMs = 174_813L,
        )
        val tokens = NetEaseLyrics.extractArtistTokens("天王寺璃奈 (CV.田中ちえ美)")
        assertTrue("田中ちえ美" in tokens)
        assertTrue("天王寺璃奈" in tokens)

        val rankedCv = NetEaseLyrics.scoreAndRank(
            candidates = listOf(cvSong),
            targetTitle = "まみむめMotor Girl",
            artistTokens = tokens,
            durationMs = 174_900L,
            album = null,
        )
        assertEquals(1, rankedCv.size)
        assertEquals(2723411964L, rankedCv.single().song.id)
    }
}
