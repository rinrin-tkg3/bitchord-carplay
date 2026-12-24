package com.music.bitchord.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.AppleCatalogue
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.canvas.AppleArtistArtRepository
import com.music.bitchord.data.canvas.CanvasArtwork
import com.music.bitchord.data.canvas.CanvasRepository
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.download.Downloads

/** The shared pages' settings and downloads, answered from the phone's own stores. */
object AndroidAppUiHost : AppUiHost {
    override val swipeToPlayNext = AppSettings.swipeToPlayNext
    override val pinnedPlaylists = AppSettings.pinnedPlaylists
    override val librarySort = AppSettings.librarySort

    @Composable
    override fun downloadedIds(): Set<String> {
        val saved by Downloads.saved.collectAsStateWithLifecycle()
        return saved.keys
    }

    @Composable
    override fun downloadedCollectionIds(): Set<String> {
        val collections by Downloads.collections.collectAsStateWithLifecycle()
        val saved by Downloads.saved.collectAsStateWithLifecycle()
        return androidx.compose.runtime.remember(collections, saved) {
            Downloads.savedReleases(saved).map { it.id }.toSet()
        }
    }

    @Composable
    override fun autoDownloadedIds(): Set<String> {
        val autoIds by com.music.bitchord.download.AutoDownloadManager.autoDownloadedIds.collectAsStateWithLifecycle()
        val saved by com.music.bitchord.download.Downloads.saved.collectAsStateWithLifecycle()
        val savedMeta by com.music.bitchord.download.Downloads.savedMetadata.collectAsStateWithLifecycle()
        return androidx.compose.runtime.remember(autoIds, saved, savedMeta) {
            com.music.bitchord.download.AutoDownloadManager.allAutoDownloadedIds()
        }
    }

    override fun isAutoDownloaded(videoId: String?): Boolean {
        return com.music.bitchord.download.AutoDownloadManager.isAutoDownloaded(videoId)
    }

    private fun canvasAllowedNow(): Boolean =
        AppSettings.animatedCanvas.value &&
            (AppSettings.meteredConnection.value != true || AppSettings.canvasOverCellular.value)

    override suspend fun releaseMotion(album: String, artist: String): CanvasArtwork? {
        if (!canvasAllowedNow() || album.isBlank() || artist.isBlank()) return null
        return CanvasRepository.canvasForAlbum(album, artist)
    }

    /**
     * The clip the artist page plays, off the same proven Apple lookup — so
     * opening the artist from the card costs nothing more, and a card never
     * moves with somebody else's face. The YouTube page it is proved against is
     * fetched only when that lookup hasn't settled already.
     */
    override suspend fun artistMotion(browseId: String, artistName: String): CanvasArtwork? {
        if (!canvasAllowedNow() || AppSettings.disableArtistVideo.value) return null
        val art = AppleArtistArtRepository.artFor(browseId, artistName) {
            YtMusicRepository.artistLanding(browseId).getOrNull()?.let(AppleCatalogue::titlesOf).orEmpty()
        }
        return art?.videoUrl?.takeUnless { AppSettings.disableArtistVideo.value }?.let { CanvasArtwork(url = it) }
    }
}
