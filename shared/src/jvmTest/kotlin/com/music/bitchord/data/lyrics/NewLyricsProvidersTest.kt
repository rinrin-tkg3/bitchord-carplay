package com.music.bitchord.data.lyrics

import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NewLyricsProvidersTest {

    // ---- AMLL ----

    @Test
    fun amllScoreAndRankMatchesIsrcAndJapaneseAndRejectsCoversAndEditions() {
        val good = AmllLyrics.SearchItem(
            id = 1L,
            musicNames = listOf("アイドル"),
            artistNames = listOf("YOASOBI"),
            albumNames = listOf("アイドル"),
            isrcs = listOf("JPP302300157"),
        )
        val cover = AmllLyrics.SearchItem(
            id = 2L,
            musicNames = listOf("アイドル (Cover)"),
            artistNames = listOf("YOASOBI"),
        )
        val tvSize = AmllLyrics.SearchItem(
            id = 3L,
            musicNames = listOf("アイドル (TV Size)"),
            artistNames = listOf("YOASOBI"),
        )
        val ranked = AmllLyrics.scoreAndRank(
            candidates = listOf(cover, tvSize, good),
            targetTitle = "アイドル",
            artistTokens = listOf("YOASOBI"),
            album = null,
            targetIsrc = "JPP302300157",
        )
        assertEquals(1, ranked.size)
        assertEquals(1L, ranked.single().item.id)
        assertTrue(ranked.single().score >= 250)
    }

    // ---- RMM Revival ----

    @Test
    fun rmmRevivalParsesTtmlSyncedLinesAndDuplicateCaseKeys() {
        val wordTtmlJson = """
            {
              "hasLyrics": true,
              "uploadAttribution": {"Uploader": {"username": "a"}},
              "UploadAttribution": {"Uploader": {"username": "b"}},
              "ttml": "<tt><body><div><p begin=\"1.0\" end=\"2.5\"><span begin=\"1.0\" end=\"1.5\">君</span><span begin=\"1.5\" end=\"2.5\">と</span></p></div></body></tt>"
            }
        """.trimIndent()
        val wordLines = RmmRevivalLyrics.parsePayload(wordTtmlJson)!!.filterNot { it.isGap }
        assertEquals(1, wordLines.size)
        assertTrue(wordLines.single().isWordSynced)
        assertEquals("君と", wordLines.single().text)

        val lineTtmlJson = """
            {
              "hasLyrics": true,
              "ttml": "<tt><body><div><p begin=\"13.561\" end=\"17.920\">不思議だね</p></div></body></tt>"
            }
        """.trimIndent()
        val lineTtml = RmmRevivalLyrics.parsePayload(lineTtmlJson)!!.filterNot { it.isGap }
        assertEquals(13_561L, lineTtml.single().timeMs)
        assertEquals("不思議だね", lineTtml.single().text)

        val syncedJson = """
            {"hasLyrics": true, "syncedLyrics": "[00:10.00]Hello\n[00:15.00]World"}
        """.trimIndent()
        val synced = RmmRevivalLyrics.parsePayload(syncedJson)!!.filterNot { it.isGap }
        assertEquals(listOf("Hello", "World"), synced.map { it.text })

        val lineLyricsJson = """
            {"hasLyrics": true, "lineLyrics": [{"time": 2.5, "text": "Second"}, {"time": 1.0, "text": "First"}]}
        """.trimIndent()
        val arrLines = RmmRevivalLyrics.parsePayload(lineLyricsJson)!!.filterNot { it.isGap }
        assertEquals(listOf("First", "Second"), arrLines.map { it.text })

        val noLyricsJson = """{"hasLyrics": false, "syncedLyrics": "[00:01.00]nope"}"""
        assertNull(RmmRevivalLyrics.parsePayload(noLyricsJson))
    }

    @Test
    fun rmmRevivalScoreAndRankFiltersDurationAndMatchesCv() {
        val good = RmmRevivalLyrics.ItunesTrack(
            trackId = 1825102222L,
            trackName = "まみむめMotor Girl",
            artistName = "天王寺璃奈 (CV.田中ちえ美)",
            collectionName = "SUMMER WARNING",
            trackTimeMillis = 174_900L,
        )
        val wrongDur = good.copy(trackId = 2L, trackTimeMillis = 90_000L)
        val ranked = RmmRevivalLyrics.scoreAndRank(
            candidates = listOf(wrongDur, good),
            targetTitle = "まみむめMotor Girl",
            artistTokens = NetEaseLyrics.extractArtistTokens("天王寺璃奈 (CV.田中ちえ美)"),
            durationMs = 175_000L,
            album = null,
        )
        assertEquals(1, ranked.size)
        assertEquals(1825102222L, ranked.single().track.trackId)
    }

    // ---- KuWo ----

    private fun encodeKuWoLrcx(plain: String): ByteArray {
        val gb18030 = Charset.forName("GB18030")
        val xored = KuWoLyrics.xorYeelion(plain.toByteArray(gb18030))
        val b64 = Base64.getEncoder().encodeToString(xored).toByteArray(Charsets.UTF_8)
        val deflated = ByteArrayOutputStream().use { out ->
            DeflaterOutputStream(out).use { it.write(b64) }
            out.toByteArray()
        }
        return "tp=content\r\n\r\n".toByteArray(Charsets.US_ASCII) + deflated
    }

    @Test
    fun kuWoDecryptLrcxRoundTripsGb18030Payload() {
        val sample = "[kuwo:113]\n[00:05.349]<2430,-2430>あ<5839,979>い<9241,4381>う"
        val encrypted = encodeKuWoLrcx(sample)
        assertEquals(sample, KuWoLyrics.decryptLrcx(encrypted))
        assertNull(KuWoLyrics.decryptLrcx("tp=none\r\n\r\n".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun kuWoParseLrcxComputesExactOctalScaleTimingAndSkipsSpacerAndCredits() {
        val lrcx = """
            [ml:1.0]
            [kuwo:113]
            [offset:0]
            [00:00.000]<0,0>海のまにまに - YOASOBI
            [00:01.000]<0,0> <0,0> <0,0>
            [00:02.000]<2430,-2430>词<5839,979>：<9241,4381>Ayase
            [00:05.349]<2430,-2430>あ<5839,979>い<9241,4381>う
            [00:06.808]<0,0>译文行
            [00:10.000]<0,1000>空<7000,1000>へ
            [00:14.000]<0,1000>飛<7000,1000>ぶ
            [00:18.000]<0,1000>よ
        """.trimIndent()

        val lines = KuWoLyrics.parseLrcx(lrcx).filterNot { it.isGap }
        assertEquals(4, lines.size)

        // [kuwo:113] octal = 75 -> scale1=7, scale2=5
        // あ: offset=(2430-2430)/14=0 -> 5349, dur=4860/10=486 -> 5835
        // い: offset=(5839+979)/14=487 -> 5836, dur=4860/10=486 -> 6322
        // う: offset=(9241+4381)/14=973 -> 6322, dur=4860/10=486 -> 6808
        val first = lines[0]
        assertEquals("あいう", first.text)
        assertTrue(first.isWordSynced)
        assertEquals(listOf(5_349L, 5_836L, 6_322L), first.words.map { it.startMs })
        assertEquals(listOf(5_835L, 6_322L, 6_808L), first.words.map { it.endMs })
        assertFalse(lines.any { it.text.contains("译文行") })
    }

    @Test
    fun kuWoParseWebLrcListAndScoreAndRank() {
        val webJson = """
            {
              "code": 200,
              "data": {
                "lrclist": [
                  {"time": "0.0", "lineLyric": "Song - Artist"},
                  {"time": "1.0", "lineLyric": "   "},
                  {"time": "2.0", "lineLyric": "作词：Someone"},
                  {"time": "5.5", "lineLyric": "Line &amp; One"},
                  {"time": "9.0", "lineLyric": "Line Two"},
                  {"time": "12.0", "lineLyric": "Line Three"}
                ]
              }
            }
        """.trimIndent()
        val lines = KuWoLyrics.parseWebLrcList(webJson)!!.filterNot { it.isGap }
        assertEquals(listOf("Line & One", "Line Two", "Line Three"), lines.map { it.text })
        assertEquals(5_500L, lines[0].timeMs)

        val good = KuWoLyrics.SearchItem(
            dcTargetId = "123",
            songName = "Snow&nbsp;halation",
            artist = "μ&apos;s",
            duration = JsonPrimitive("259"),
        )
        val bootleg = KuWoLyrics.SearchItem(
            dcTargetId = "456",
            songName = "Snow halation (Bootleg)",
            artist = "DJ X",
            duration = JsonPrimitive(259),
        )
        val ranked = KuWoLyrics.scoreAndRank(
            candidates = listOf(bootleg, good),
            targetTitle = "Snow halation",
            artistTokens = listOf("μ's"),
            targetDurationSec = 259,
            album = null,
        )
        assertEquals(1, ranked.size)
        assertEquals("123", ranked.single().item.dcTargetId)
    }

    // ---- LunaBeat ----

    @Test
    fun lunaBeatFindBestMatchesSupportsMultiAliasArtistsAndFiltersCovers() {
        val good = LunaBeatLyrics.compileEntry(
            LunaBeatLyrics.IndexSong(
                id = "a",
                title = "Baby One More Time",
                artists = listOf("布兰妮·斯皮尔斯", "Britney Spears"),
                album = "Baby One More Time",
                path = "lyrics/4b/a.ttml",
            ),
        )!!
        val cover = LunaBeatLyrics.compileEntry(
            LunaBeatLyrics.IndexSong(
                id = "b",
                title = "Baby One More Time (Cover)",
                artists = listOf("Britney Spears"),
                path = "lyrics/4b/b.ttml",
            ),
        )!!
        val matches = LunaBeatLyrics.findBestMatches(
            entries = listOf(cover, good),
            targetTitle = "Baby One More Time",
            artistTokens = listOf("Britney Spears"),
            album = null,
        )
        assertEquals(1, matches.size)
        assertEquals("a", matches.single().song.id)
    }

    // ---- Genie ----

    @Test
    fun genieParseMslJsonpKeeps100msLyricAndStripsCredits() {
        val jsonp = """cb({"0":"作词 : Ayase","100":"無敵の笑顔で荒らすメディア","2900":"知りたいその秘密ミステリアス","5900":"抜けてるとこさえ彼女のエリア"});"""
        val lines = GenieLyrics.parseMslJsonp(jsonp, "アイドル", "YOASOBI")!!.filterNot { it.isGap }
        assertEquals(3, lines.size)
        assertEquals(100L, lines[0].timeMs)
        assertEquals("無敵の笑顔で荒らすメディア", lines[0].text)
    }

    @Test
    fun genieScoreAndRankHandlesNestedObjectsAndKoreanOstParentheticals() {
        val good = GenieLyrics.SearchItem(
            songId = "101122798",
            songName = GenieLyrics.LocalizedText(original = "アイドル (애니메이션 '최애의 아이' 1기 오프닝곡)"),
            artistName = GenieLyrics.LocalizedText(original = "YOASOBI"),
            albumName = GenieLyrics.LocalizedText(original = "アイドル"),
            duration = GenieLyrics.DurationNode(text = "3:33", time = 213),
        )
        val wrong = GenieLyrics.SearchItem(
            songId = "999",
            songName = GenieLyrics.LocalizedText(original = "アイドル (Cover)"),
            artistName = GenieLyrics.LocalizedText(original = "YOASOBI"),
            duration = GenieLyrics.DurationNode(text = "3:33", time = 213),
        )
        val ranked = GenieLyrics.scoreAndRank(
            candidates = listOf(wrong, good),
            targetTitle = "アイドル",
            artistTokens = listOf("YOASOBI"),
            targetDurationSec = 213,
            album = null,
        )
        assertNotNull(ranked.singleOrNull())
        assertEquals("101122798", ranked.single().item.songId)
    }
}
