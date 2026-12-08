package com.music.bitchord.widget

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
}
