package com.music.bitchord.data.lyrics

import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KuGouKrcTest {

    private val krcKey = intArrayOf(
        64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206, 210, 110, 105,
    )

    private fun encodeKrc(plain: String): ByteArray {
        val compressed = ByteArrayOutputStream().use { out ->
            DeflaterOutputStream(out).use { it.write(plain.toByteArray(Charsets.UTF_8)) }
            out.toByteArray()
        }
        val result = ByteArray(4 + compressed.size)
        result[0] = 'k'.code.toByte()
        result[1] = 'r'.code.toByte()
        result[2] = 'c'.code.toByte()
        result[3] = '1'.code.toByte()
        for (i in compressed.indices) {
            result[4 + i] = (compressed[i].toInt() xor krcKey[i % krcKey.size]).toByte()
        }
        return result
    }

    @Test
    fun decryptKrcRoundTripsValidPayloadAndRejectsInvalidHeader() {
        val sample = "[id:$0]\n[5480,2722]<0,176,0>ギ<176,152,0>ア<328,296,0>を"
        val encrypted = encodeKrc(sample)
        assertEquals(sample, KuGou.decryptKrc(encrypted))

        assertNull(KuGou.decryptKrc(byteArrayOf()))
        assertNull(KuGou.decryptKrc("lrc1invalid".toByteArray(Charsets.UTF_8)))
        assertNull(KuGou.decryptKrc("krc1notzlib".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun parseKrcUsesRelativeWordOffsetsPreservesParensAndStripsCreditsAndHeaders() {
        val krc = """
            [id:$0]
            [ti:まみむめMotor Girl]
            [ar:田中ちえ美]
            [language:eyJjb250ZW50IjpbXX0=]
            [0,1500]<0,500,0>まみむめMotor Girl - <500,500,0>田中ちえ美
            [1500,1000]<0,500,0>作词：<500,500,0>畑亜貴
            [5480,2722]<0,176,0>ギ<176,152,0>ア<328,296,0>を
            [10000,2400]<0,400,0>Movin' <400,400,0>On<800,500,0>(Movin' <1300,600,0>On)
            [20000,1000]<0,500,0>纯音乐，请欣赏
            [25000,1000]<0,500,0>编曲：<500,500,0>誰か
        """.trimIndent()

        val lines = KuGou.parseKrc(krc).filterNot { it.isGap }
        assertEquals(2, lines.size)

        // First line: relative offsets MUST be added to lineStartMs (5480).
        val first = lines[0]
        assertEquals("ギアを", first.text)
        assertEquals(5_480L, first.timeMs)
        assertTrue(first.isWordSynced)
        assertEquals(listOf("ギ", "ア", "を"), first.words.map { it.text })
        assertEquals(listOf(5_480L, 5_656L, 5_808L), first.words.map { it.startMs })
        assertEquals(listOf(5_656L, 5_808L, 6_104L), first.words.map { it.endMs })

        // Second line: parenthesized text remains intact.
        val second = lines[1]
        assertEquals("Movin' On(Movin' On)", second.text)
        assertTrue(second.isWordSynced)
        assertEquals(10_000L, second.words.first().startMs)
        assertEquals(11_900L, second.words.last().endMs)
    }

    @Test
    fun parseKrcAppliesOffsetTagAndRejectsPureMusic() {
        val krc = """
            [offset:500]
            [5000,1500]<0,500,0>歌<500,500,0>う
            [8000,1500]<0,500,0>君<500,500,0>へ
            [11000,1500]<0,500,0>届<500,500,0>く
            [14000,1500]<0,500,0>よ
        """.trimIndent()
        val lines = KuGou.parseKrc(krc).filterNot { it.isGap }
        assertEquals(4_500L, lines[0].timeMs)
        assertEquals(4_500L, lines[0].words.first().startMs)
        assertEquals(5_000L, lines[0].words[1].startMs)

        val pureMusic = "[0,1000]<0,1000,0>纯音乐，请欣赏"
        assertTrue(KuGou.parseKrc(pureMusic).isEmpty())
    }

    @Test
    fun matchScoreSupportsVoiceActorTokensAndRejectsFanCovers() {
        val cvMatch = KuGou.matchScore(
            candTitle = "まみむめMotor Girl",
            candArtist = "田中ちえ美",
            candDurationSec = 175,
            targetTitle = "まみむめMotor Girl",
            targetArtist = "天王寺璃奈 (CV.田中ちえ美)",
            targetDurationSec = 175,
        )
        assertNotNull(cvMatch)

        val fanCover = KuGou.matchScore(
            candTitle = "ジングルベルがとまらない（翻自 Aqours）",
            candArtist = "誰か",
            candDurationSec = 288,
            targetTitle = "ジングルベルがとまらない",
            targetArtist = "Aqours",
            targetDurationSec = 288,
        )
        assertNull(fanCover)

        val musicBox = KuGou.matchScore(
            candTitle = "Snow halation (オルゴール)",
            candArtist = "μ's",
            candDurationSec = 259,
            targetTitle = "Snow halation",
            targetArtist = "μ's",
            targetDurationSec = 259,
        )
        assertNull(musicBox)

        val coverArtist = KuGou.matchScore(
            candTitle = "アイドル",
            candArtist = "Cover Artist",
            candDurationSec = 213,
            targetTitle = "アイドル",
            targetArtist = "YOASOBI",
            targetDurationSec = 213,
        )
        assertNull(coverArtist)
    }
}
