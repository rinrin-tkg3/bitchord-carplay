package com.music.bitchord.data.lyrics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BackgroundTagTest {

    // Praise — Elevation Worship, as BetterLyrics writes it: every syllable
    // stamped at both ends, the backing vocal on a `[bg:]` row of its own.
    private val praise = """
        [00:17.50]<00:17.50><00:17.50>Praise <00:18.10><00:18.10>the <00:18.40><00:18.40>Lord<00:19.00><00:19.00>
        [bg:<00:19.29><00:19.29>(Let <00:19.584><00:19.584>eve<00:19.822><00:19.822>ry<00:20.034><00:20.034>thing)<00:20.317><00:20.317>]
        [00:21.00]<00:21.00><00:21.00>Next <00:21.50><00:21.50>line<00:22.00><00:22.00>
    """.trimIndent()

    private fun sung(lines: List<LyricLine>) = lines.filterNot { it.isGap }

    @Test
    fun aBgRowBecomesTheBackingVocalOfTheLineAboveIt() {
        for (lines in listOf(EnhancedLrc.parse(praise), LrcLib.parseLrc(praise))) {
            val sung = sung(lines)
            assertEquals(listOf("Praise the Lord", "Next line"), sung.map { it.text })
            val backing = assertNotNull(sung[0].background)
            assertEquals("(Let everything)", backing.text)
            assertEquals(listOf("(Let", "everything)"), backing.words.map { it.text })
            assertEquals(19_290L, backing.timeMs)
            assertEquals(20_317L, backing.endMs)
            assertNull(sung[1].background)
        }
    }

    @Test
    fun syllablesStampedAtBothEndsStayOneWord() {
        val everything = sung(EnhancedLrc.parse(praise))[0].background!!.words[1]
        assertEquals(19_584L, everything.startMs)
        assertEquals(20_317L, everything.endMs)
        assertEquals(listOf(19_584L, 19_822L, 20_034L), everything.syllables.map { it.startMs })
        assertEquals(listOf(19_822L, 20_034L, 20_317L), everything.syllables.map { it.endMs })
    }

    @Test
    fun theProviderPathKeepsTheBackingVocal() {
        val lines = sung(assertNotNull(ProviderLyrics.parse(praise)))
        assertEquals("(Let everything)", lines[0].background?.text)
    }

    @Test
    fun anUntimedBgRowSharesTheLeadsStamp() {
        val line = sung(LrcLib.parseLrc("[00:05.00]Hold on\n[bg: (hold on) ]")).single()
        assertEquals("Hold on", line.text)
        assertEquals(LyricLine(5_000L, "(hold on)"), line.background)
    }

    @Test
    fun twoBgRowsUnderOneLineAreOneBackingLine() {
        val line = sung(LrcLib.parseLrc("[00:05.00]Lead\n[bg:(ooh)]\n[bg:(aah)]")).single()
        assertEquals("(ooh) (aah)", line.background?.text)
    }

    @Test
    fun aTimedBgRowGoesUnderTheSingingItFollows() {
        val lines = sung(LrcLib.parseLrc("[00:05.00][00:45.00]Chorus\n[bg:<00:46.00>(echo)<00:47.00>]"))
        assertNull(lines[0].background)
        assertEquals("(echo)", lines[1].background?.text)
    }

    @Test
    fun aBgRowBeforeAnyLineIsDropped() {
        assertEquals(listOf("Lead"), sung(LrcLib.parseLrc("[bg:(ooh)]\n[00:05.00]Lead")).map { it.text })
    }

    @Test
    fun enhancedLrcPreservesOverlappingTtmlBackingVocalsWithoutTruncatingLead() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <head><metadata>
                <ttm:agent type="person" xml:id="v1"/>
                <ttm:agent type="other" xml:id="v2"/>
              </metadata></head>
              <body><div>
                <p begin="00:31.291" end="00:33.861" ttm:agent="v2">
                  <span begin="00:31.291" end="00:31.635">逆</span><span begin="00:31.635" end="00:31.882">さ</span><span begin="00:31.882" end="00:32.363">ま</span><span begin="00:32.363" end="00:32.756">に</span><span begin="00:32.756" end="00:33.090">映</span><span begin="00:33.090" end="00:33.861">る</span>
                  <span ttm:role="x-bg" begin="00:33.270" end="00:37.278"><span begin="00:33.270" end="00:33.598">(It’s</span> <span begin="00:33.598" end="00:33.914">a</span><span begin="00:33.914" end="00:34.250">no</span><span begin="00:34.250" end="00:34.593">ther</span> <span begin="00:34.593" end="00:37.278">world)</span></span>
                </p>
                <p begin="00:34.631" end="00:38.749" ttm:agent="v1">
                  <span begin="00:34.631" end="00:34.937">こ</span><span begin="00:34.937" end="00:35.102">ん</span><span begin="00:35.102" end="00:35.485">な</span> <span begin="00:35.819" end="00:36.647">私</span><span begin="00:36.647" end="00:37.000">で</span><span begin="00:37.000" end="00:37.181">い</span><span begin="00:37.181" end="00:37.361">い</span><span begin="00:37.361" end="00:37.868">の</span><span begin="00:37.868" end="00:38.022">か</span><span begin="00:38.022" end="00:38.749">な…</span>
                  <span ttm:role="x-bg" begin="00:38.749" end="00:41.779"><span begin="00:38.749" end="00:39.389">(I’m</span> <span begin="00:39.389" end="00:40.081">wo</span><span begin="00:40.081" end="00:41.779">rried)</span></span>
                </p>
              </div></body>
            </tt>
        """.trimIndent()

        val parsed = TtmlLyrics.parse(ttml)
        val enhanced = parsed.toEnhancedLrc()
        val roundTripped = sung(LrcLib.parseLrc(enhanced).withBackgroundVocals())

        assertEquals(2, roundTripped.size)

        // L8: overlapping backing vocal must NOT cut lead's final "る" (33.86s) short to 33.27s
        val l8 = roundTripped[0]
        assertEquals("逆さまに映る", l8.text)
        assertEquals(LyricAlignment.End, l8.alignment)
        assertEquals(33_860L, l8.words.last().endMs)
        val l8Bg = assertNotNull(l8.background)
        assertEquals("(It’s another world)", l8Bg.text)
        assertEquals(33_270L, l8Bg.timeMs)
        assertEquals(37_270L, l8Bg.endMs)
        assertEquals(3, l8Bg.words[1].syllables.size)

        // L9: all 10 lead tokens stay on lead (ending 38.74s); chorus stays at 38.74s..41.77s
        val l9 = roundTripped[1]
        assertEquals("こんな私でいいのかな…", l9.text)
        assertEquals(10, l9.words.size)
        assertEquals(38_740L, l9.words.last().endMs)
        val l9Bg = assertNotNull(l9.background)
        assertEquals("(I’m worried)", l9Bg.text)
        assertEquals(38_740L, l9Bg.timeMs)
        assertEquals(41_770L, l9Bg.endMs)
        assertEquals(2, l9Bg.words[1].syllables.size)
    }
}
