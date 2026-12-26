package com.music.bitchord.data.lyrics

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PetitLyricsTest {

    private fun buildSyntheticLsy(
        centiseconds: List<Int>,
        protectionId: Int,
        switchFlag: Boolean,
        lineLength: Int = 16,
    ): ByteArray {
        val lineCount = centiseconds.size
        val totalSize = 0xcc + 2 * lineCount + lineLength * lineCount
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        "MHDROBJT".toByteArray(Charsets.US_ASCII).copyInto(buf.array(), 0)
        buf.put(0x19, if (switchFlag) 1 else 0)
        buf.putShort(0x1a, (protectionId and 0xFFFF).toShort())
        buf.putInt(0x38, lineCount)
        buf.putShort(0x42, (lineLength and 0xFFFF).toShort())
        val key = PetitLyrics.deriveLsyKey(protectionId, switchFlag)
        for (i in centiseconds.indices) {
            val encoded = (centiseconds[i] and 0xFFFF) xor key
            buf.putShort(0xcc + 2 * i, encoded.toShort())
        }
        return buf.array()
    }

    @Test
    fun deriveLsyKeyMatchesSwitchFlagScheduleAndIsInvolution() {
        assertEquals(0xE726, PetitLyrics.deriveLsyKey(0xE726, switchFlag = false))
        assertEquals(0xD8DA, PetitLyrics.deriveLsyKey(0xE726, switchFlag = true))
        assertEquals(0xE726, PetitLyrics.deriveLsyKey(0xD8DA, switchFlag = true))
    }

    @Test
    fun decodeLsyTimingsDecodesXorTimestampsAndUnwraps16BitRollover() {
        val rawUnwrapped = buildSyntheticLsy(
            centiseconds = listOf(100, 35_000, 65_000, 400),
            protectionId = 0xE726,
            switchFlag = true,
        )
        val decoded = PetitLyrics.decodeLsyTimings(rawUnwrapped)
        assertEquals(listOf(1_000L, 350_000L, 650_000L, 659_360L), decoded)

        val rawPlainKey = buildSyntheticLsy(
            centiseconds = listOf(0, 520, 1_234),
            protectionId = 0x5A3C,
            switchFlag = false,
            lineLength = 0,
        )
        assertEquals(listOf(0L, 5_200L, 12_340L), PetitLyrics.decodeLsyTimings(rawPlainKey))
    }

    @Test
    fun decodeLsyTimingsRejectsTruncatedOrMismatchedGeometry() {
        assertNull(PetitLyrics.decodeLsyTimings(ByteArray(32)))

        val valid = buildSyntheticLsy(
            centiseconds = listOf(100, 200, 300),
            protectionId = 0x1234,
            switchFlag = false,
            lineLength = 12,
        )
        assertNull(PetitLyrics.decodeLsyTimings(valid.copyOf(valid.size - 1)))
        assertNull(PetitLyrics.decodeLsyTimings(valid + byteArrayOf(0)))
    }

    @Test
    fun zipLsyWithPlainTextAlignsLinesPreservesInteriorBreaksAndStripsTrailingBlanks() {
        val timings = listOf(10_000L, 15_000L, 25_000L, 30_000L)
        val plain = "えがおが見たくて\r\n\r\n今年も迷うの\r\nプレゼント探しに街へ\r\n\r\n"

        val lines = assertNotNull(PetitLyrics.zipLsyWithPlainText(timings, plain))
        val sung = lines.filterNot { it.isGap }
        assertEquals(
            listOf("えがおが見たくて", "今年も迷うの", "プレゼント探しに街へ"),
            sung.map { it.text },
        )
        assertEquals(listOf(10_000L, 25_000L, 30_000L), sung.map { it.timeMs })
        // Blank row at 15_000L bounds the first phrase cleanly.
        assertEquals(15_000L, sung[0].sungUntilMs)
    }

    @Test
    fun zipLsyWithPlainTextRejectsMismatchedRowCounts() {
        val timings = listOf(1_000L, 2_000L, 3_000L)
        val plain = "1行目\n2行目"
        assertNull(PetitLyrics.zipLsyWithPlainText(timings, plain))
    }

    @Test
    fun classifyPayloadRecognizesXmlPrologueBomWsyAndLsyBinary() {
        val xmlWithPrologue = """<?xml version="1.0" encoding="UTF-8"?><wsy><line /></wsy>"""
            .toByteArray(Charsets.UTF_8)
        assertEquals(
            PetitLyrics.PayloadKind.WORD_SYNC,
            PetitLyrics.classifyPayload(xmlWithPrologue, declaredType = 3),
        )

        val bomWsy = "\uFEFF<!-- comment --><wsy><line /></wsy>".toByteArray(Charsets.UTF_8)
        assertEquals(
            PetitLyrics.PayloadKind.WORD_SYNC,
            PetitLyrics.classifyPayload(bomWsy, declaredType = 0),
        )

        val lsy = buildSyntheticLsy(listOf(100, 200), protectionId = 0x1111, switchFlag = false)
        assertEquals(
            PetitLyrics.PayloadKind.LINE_SYNC,
            PetitLyrics.classifyPayload(lsy, declaredType = 3),
        )

        val plain = "普通のテキスト歌詞\n2行目".toByteArray(Charsets.UTF_8)
        assertEquals(
            PetitLyrics.PayloadKind.TEXT,
            PetitLyrics.classifyPayload(plain, declaredType = 1),
        )
    }

    @Test
    fun parseWsyHandlesZeroStartTimeJapaneseCharsAndBlankLinestring() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <wsy>
              <line>
                <linestring></linestring>
                <word><starttime>0</starttime><endtime>300</endtime><wordstring>ま</wordstring></word>
                <word><starttime>300</starttime><endtime>600</endtime><wordstring>み</wordstring></word>
                <word><starttime>600</starttime><endtime>900</endtime><wordstring>む</wordstring></word>
                <word><starttime>900</starttime><endtime>1200</endtime><wordstring>め</wordstring></word>
              </line>
              <line>
                <linestring>Motor Girl</linestring>
                <word><starttime>2000</starttime><endtime>2400</endtime><wordstring>Motor </wordstring></word>
                <word><starttime>2400</starttime><endtime>2900</endtime><wordstring>Girl</wordstring></word>
              </line>
            </wsy>
        """.trimIndent()

        val lines = PetitLyrics.parseWsy(xml).filterNot { it.isGap }
        assertEquals(2, lines.size)
        assertEquals("まみむめ", lines[0].text)
        assertEquals(0L, lines[0].timeMs)
        assertTrue(lines[0].isWordSynced)
        assertEquals(listOf("ま", "み", "む", "め"), lines[0].words.map { it.text })
        assertEquals("Motor Girl", lines[1].text)
        assertEquals(listOf("Motor", "Girl"), lines[1].words.map { it.text })
    }

    @Test
    fun parseWsyKeepsUnspacedLatinWordsSeparateAndMergesExplicitSyllables() {
        val unspacedLatin = """
            <wsy>
              <line>
                <linestring>Hello world</linestring>
                <word><starttime>1000</starttime><endtime>1400</endtime><wordstring>Hello</wordstring></word>
                <word><starttime>1500</starttime><endtime>2000</endtime><wordstring>world</wordstring></word>
              </line>
            </wsy>
        """.trimIndent()
        val unspaced = PetitLyrics.parseWsy(unspacedLatin).filterNot { it.isGap }.single()
        assertEquals(listOf("Hello", "world"), unspaced.words.map { it.text })

        val spacedSyllables = """
            <wsy>
              <line>
                <linestring>together now</linestring>
                <word><starttime>1000</starttime><endtime>1200</endtime><wordstring>to</wordstring></word>
                <word><starttime>1200</starttime><endtime>1500</endtime><wordstring>gether </wordstring></word>
                <word><starttime>1600</starttime><endtime>2000</endtime><wordstring>now</wordstring></word>
              </line>
            </wsy>
        """.trimIndent()
        val spaced = PetitLyrics.parseWsy(spacedSyllables).filterNot { it.isGap }.single()
        assertEquals(listOf("together", "now"), spaced.words.map { it.text })
        assertEquals(2, spaced.words[0].syllables.size)
    }

    @Test
    fun parseWsyDegradesIdenticalTimestampWordsToLineSync() {
        val xml = """
            <wsy>
              <line>
                <linestring>Same time line</linestring>
                <word><starttime>5000</starttime><endtime>8000</endtime><wordstring>Same </wordstring></word>
                <word><starttime>5000</starttime><endtime>8000</endtime><wordstring>time </wordstring></word>
                <word><starttime>5000</starttime><endtime>8000</endtime><wordstring>line</wordstring></word>
              </line>
            </wsy>
        """.trimIndent()

        val line = PetitLyrics.parseWsy(xml).filterNot { it.isGap }.single()
        assertEquals(5_000L, line.timeMs)
        assertEquals(8_000L, line.sungUntilMs)
        assertFalse(line.isWordSynced)
        assertTrue(line.words.isEmpty())
    }
}
