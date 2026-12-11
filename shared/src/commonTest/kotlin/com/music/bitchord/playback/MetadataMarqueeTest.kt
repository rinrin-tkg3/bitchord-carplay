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
    fun `long japanese text holds at start then scrolls right to left within maxChars`() {
        val text = "モグラとコンクリート - EP"
        assertTrue(MetadataMarquee.needsScroll(text, 10))

        // Holds at index 0 for START_HOLD_STEPS ticks
        for (t in 0 until MetadataMarquee.START_HOLD_STEPS) {
            assertEquals("モグラとコンクリート", MetadataMarquee.windowAt(text, 10, t))
        }
        // Then advances 1 character right-to-left per tick
        assertEquals("グラとコンクリート ", MetadataMarquee.windowAt(text, 10, MetadataMarquee.START_HOLD_STEPS + 1))
        assertEquals("ラとコンクリート -", MetadataMarquee.windowAt(text, 10, MetadataMarquee.START_HOLD_STEPS + 2))
        assertEquals("とコンクリート - ", MetadataMarquee.windowAt(text, 10, MetadataMarquee.START_HOLD_STEPS + 3))

        // Loops smoothly and never exceeds maxChars
        for (t in 0..40) {
            val w = MetadataMarquee.windowAt(text, 10, t)
            assertEquals(10, w.length, "Unexpected window length at tick $t: '$w'")
        }
    }

    @Test
    fun `surrogate pairs are never split across marquee window boundaries`() {
        val text = "🎵🎶夜明けのメロディー✨🌟テスト曲名"
        for (t in 0..30) {
            val w = MetadataMarquee.windowAt(text, 8, t)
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
