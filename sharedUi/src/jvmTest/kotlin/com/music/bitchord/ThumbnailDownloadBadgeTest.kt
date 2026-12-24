package com.music.bitchord

import com.music.bitchord.ui.components.ThumbnailBadgeKind
import com.music.bitchord.ui.components.resolveThumbnailDownloadBadge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThumbnailDownloadBadgeTest {

    @Test
    fun `smart and manual track downloads resolve distinct badges`() {
        val downloaded = setOf("vid_manual", "vid_auto")
        val auto = setOf("vid_auto")

        assertEquals(
            ThumbnailBadgeKind.MANUAL,
            resolveThumbnailDownloadBadge(
                videoId = "vid_manual",
                browseId = null,
                isArtist = false,
                downloadedIds = downloaded,
                autoDownloadedIds = auto,
                downloadedCollectionIds = emptySet(),
            ),
        )
        assertEquals(
            ThumbnailBadgeKind.AUTO,
            resolveThumbnailDownloadBadge(
                videoId = "vid_auto",
                browseId = null,
                isArtist = false,
                downloadedIds = downloaded,
                autoDownloadedIds = auto,
                downloadedCollectionIds = emptySet(),
            ),
        )
        assertNull(
            resolveThumbnailDownloadBadge(
                videoId = "vid_stream_only",
                browseId = null,
                isArtist = false,
                downloadedIds = downloaded,
                autoDownloadedIds = auto,
                downloadedCollectionIds = emptySet(),
            ),
        )
    }

    @Test
    fun `downloaded albums and playlists resolve manual badge while artists do not`() {
        val collections = setOf("PL123", "MPREb_abc")
        assertEquals(
            ThumbnailBadgeKind.MANUAL,
            resolveThumbnailDownloadBadge(
                videoId = null,
                browseId = "VLPL123",
                isArtist = false,
                downloadedIds = emptySet(),
                autoDownloadedIds = emptySet(),
                downloadedCollectionIds = collections,
            ),
        )
        assertNull(
            resolveThumbnailDownloadBadge(
                videoId = "vid_auto",
                browseId = "UC_artist",
                isArtist = true,
                downloadedIds = setOf("vid_auto"),
                autoDownloadedIds = setOf("vid_auto"),
                downloadedCollectionIds = collections,
            ),
        )
    }
}
