package com.music.bitchord.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaWidgetLyricsSnapshotTest {

    @Test
    fun `empty snapshot never enters lyrics display mode`() {
        assertFalse(MediaWidgetSnapshot.EMPTY.hasDisplayableLyrics)
    }

    @Test
    fun `active track with current or next lyric enters lyrics mode when enabled`() {
        val active = MediaWidgetSnapshot(
            mediaId = "vid1",
            title = "Eureka",
            artist = "Sakanaction",
            artworkUrl = "https://example.com/art.jpg",
            isPlaying = true,
            hasPrevious = true,
            hasNext = true,
            currentLyric = "東京の夜を歩いてる",
            nextLyric = "小さな光を見つけた",
            showLyrics = true,
        )
        assertTrue(active.hasDisplayableLyrics)

        val introOnly = active.copy(currentLyric = "", nextLyric = "最初のフレーズ")
        assertTrue(introOnly.hasDisplayableLyrics)

        val disabled = active.copy(showLyrics = false)
        assertFalse(disabled.hasDisplayableLyrics)

        val noLyrics = active.copy(currentLyric = "", nextLyric = "")
        assertFalse(noLyrics.hasDisplayableLyrics)
    }

    @Test
    fun `transition math identifies 3-line promotion vs seek jump and eases monotonically`() {
        assertTrue(
            WidgetLyricTransitionMath.isLinePromotion(
                prevCurrent = "結末を少し書き換えよう今",
                prevNext = "不器用に咲いた花",
                newCurrent = "不器用に咲いた花",
            ),
        )
        assertFalse(
            WidgetLyricTransitionMath.isLinePromotion(
                prevCurrent = "結末を少し書き換えよう今",
                prevNext = "不器用に咲いた花",
                newCurrent = "全く別のサビの行",
            ),
        )
        assertFalse(
            WidgetLyricTransitionMath.isLinePromotion(
                prevCurrent = "同じ行",
                prevNext = "同じ行",
                newCurrent = "同じ行",
            ),
        )

        assertEquals(0f, WidgetLyricTransitionMath.easeOutCubic(0f), 1e-5f)
        assertEquals(1f, WidgetLyricTransitionMath.easeOutCubic(1f), 1e-5f)
        var prev = -1f
        for (f in WidgetLyricTransitionMath.ANIMATION_FRACTIONS) {
            val eased = WidgetLyricTransitionMath.easeOutCubic(f)
            assertTrue("Expected monotonic easing", eased > prev)
            prev = eased
        }
        assertEquals(1f, prev, 1e-5f)
    }

    @Test
    fun `measureStage preserves aspect ratio and bounds bitmap dimensions`() {
        val wide = MediaWidgetLyricsCanvas.measureStage(
            style = MediaWidgetLyricsCanvas.Style.WIDE,
            stageWidthDp = 300f,
            stageHeightDp = 100f,
            density = 3.5f,
        )
        assertTrue(wide.widthPx in 16..640)
        assertTrue(wide.heightPx in 16..220)
        val aspect = wide.widthPx.toFloat() / wide.heightPx.toFloat()
        assertEquals(3f, aspect, 0.1f)

        val compact = MediaWidgetLyricsCanvas.measureStage(
            style = MediaWidgetLyricsCanvas.Style.COMPACT,
            stageWidthDp = 120f,
            stageHeightDp = 70f,
            density = 3f,
        )
        assertTrue(compact.widthPx in 16..360)
        assertTrue(compact.heightPx in 16..180)

        val pill = MediaWidgetLyricsCanvas.measureStage(
            style = MediaWidgetLyricsCanvas.Style.PILL,
            stageWidthDp = 220f,
            stageHeightDp = 24f,
            density = 3f,
        )
        assertTrue(pill.widthPx in 16..520)
        assertTrue(pill.heightPx in 16..72)
    }
}

