package com.music.bitchord.playback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetadataMarqueeTest {

    @Test
    fun `short text within limit does not scroll`() {
        assertFalse(MetadataMarquee.needsScroll("徳川eq", 10))
        assertEquals("徳川eq", MetadataMarquee.windowAt("徳川eq", 10, tick = 0))
        assertEquals("徳川eq", MetadataMarquee.windowAt("徳川eq", 10, tick = 7))
        assertFalse(MetadataMarquee.needsScroll("", 10))
        assertFalse(MetadataMarquee.needsScroll(null, 10))
    }

    @Test
    fun `english ascii characters count as half width (2 english = 1 hiragana)`() {
        // maxChars = 10 full-width units = 20 half-width ASCII characters
        val twentyAscii = "ABCDEFGHIJKLMNOPQRST"
        assertEquals(20, MetadataMarquee.displayWidthUnits(twentyAscii))
        assertFalse(MetadataMarquee.needsScroll(twentyAscii, maxChars = 10))
        assertEquals(twentyAscii, MetadataMarquee.windowAt(twentyAscii, maxChars = 10, tick = 4))

        val twentyOneAscii = "ABCDEFGHIJKLMNOPQRSTU"
        assertTrue(MetadataMarquee.needsScroll(twentyOneAscii, maxChars = 10))
        assertEquals(twentyAscii, MetadataMarquee.windowAt(twentyOneAscii, maxChars = 10, tick = 0))
        assertEquals(
            "BCDEFGHIJKLMNOPQRSTU",
            MetadataMarquee.windowAt(twentyOneAscii, maxChars = 10, tick = MetadataMarquee.START_HOLD_STEPS + 1),
        )

        // 10 full-width hiragana = 20 half-width units -> fits exactly without scrolling
        val tenHiragana = "あいうえおかきくけこ"
        assertEquals(20, MetadataMarquee.displayWidthUnits(tenHiragana))
        assertFalse(MetadataMarquee.needsScroll(tenHiragana, maxChars = 10))

        // 11 full-width hiragana = 22 units -> scrolls
        val elevenHiragana = "あいうえおかきくけこさ"
        assertTrue(MetadataMarquee.needsScroll(elevenHiragana, maxChars = 10))
    }

    @Test
    fun `long mixed japanese and english text holds at start then scrolls within full-width budget`() {
        // "モグラとコンクリート" (10 full-width = 20 units) + " - EP" (5 ASCII = 5 units) = 25 units (> 20)
        val text = "モグラとコンクリート - EP"
        assertEquals(25, MetadataMarquee.displayWidthUnits(text))
        assertTrue(MetadataMarquee.needsScroll(text, 10))
        // Fits at 13 full-width units (26 half-width units) without scrolling
        assertFalse(MetadataMarquee.needsScroll(text, 13))

        // Holds at index 0 for START_HOLD_STEPS ticks: 10 full-width = exactly 20 units
        for (t in 0 until MetadataMarquee.START_HOLD_STEPS) {
            assertEquals("モグラとコンクリート", MetadataMarquee.windowAt(text, 10, t))
        }
        // Advances 1 char: "グラとコンクリート" (9*2=18) + " -" (2) = 20 units
        assertEquals("グラとコンクリート -", MetadataMarquee.windowAt(text, 10, MetadataMarquee.START_HOLD_STEPS + 1))

        // Loops smoothly and NEVER exceeds maxChars * 2 half-width units
        for (t in 0..45) {
            val w = MetadataMarquee.windowAt(text, 10, t)
            val units = MetadataMarquee.displayWidthUnits(w)
            assertTrue(units in 19..20, "Unexpected window width $units at tick $t: '$w'")
        }
    }

    @Test
    fun `surrogate pairs are never split across marquee window boundaries`() {
        val text = "🎵🎶夜明けのメロディー✨🌟テスト曲名"
        for (t in 0..30) {
            val w = MetadataMarquee.windowAt(text, 8, t)
            assertTrue(MetadataMarquee.displayWidthUnits(w) <= 16)
            // Verify no lone surrogates exist
            var i = 0
            while (i < w.length) {
                val c = w[i]
                assertFalse(c.isLowSurrogate(), "Found stray low surrogate at $i in '$w'")
                if (c.isHighSurrogate()) {
                    assertTrue(i + 1 < w.length && w[i + 1].isLowSurrogate(), "Split high surrogate in '$w'")
                    i += 2
                } else {
                    i += 1
                }
            }
        }
    }
}
