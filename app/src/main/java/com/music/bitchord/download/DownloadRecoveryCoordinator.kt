package com.music.bitchord.download

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.core.net.toUri
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.model.Song
import kotlinx.serialization.Serializable
import java.io.File
import java.util.Locale

@Serializable
data class DownloadBackupSnapshot(
    val saved: Map<String, String> = emptyMap(),
    val metadata: Map<String, SavedSongMetadata> = emptyMap(),
    val collections: Map<String, SavedCollection> = emptyMap(),
    val autoDownloadedIds: List<String> = emptyList(),
    val autoTargetIds: List<String> = emptyList(),
    val pendingRestore: List<SavedSongMetadata> = emptyList(),
)

internal data class DownloadRelinkReport(
    val existingValid: Int = 0,
    val matchedFromBackup: Int = 0,
    val discoveredFromTags: Int = 0,
    val pendingRedownload: Int = 0,
    val awaitingPermission: Int = 0,
) {
    val totalLinked: Int
        get() = existingValid + matchedFromBackup + discoveredFromTags
}

internal object DownloadRecoveryCoordinator {

    private val NON_ALNUM = Regex("[^\\p{L}\\p{Nd}]+")
    private val DEDUPE_SUFFIX = Regex("\\s*\\(\\d+\\)$")

    /**
     * Pure decision on whether an unreadable URI may safely be pruned from
     * saved records. Never prune `content://` URIs when storage permission is
     * missing — the file may still exist in `Music/BitChord` after a restore
     * or reinstall.
     */
    fun shouldForgetUnreadableScheme(scheme: String?, hasStoragePermission: Boolean): Boolean =
        when (scheme) {
            "file" -> true
            "content" -> hasStoragePermission
            else -> true
        }

    fun shouldForgetUnreadableUri(uri: Uri, hasStoragePermission: Boolean): Boolean =
        shouldForgetUnreadableScheme(uri.scheme, hasStoragePermission)

    fun normalizeMatchToken(value: String?): String {
        if (value.isNullOrBlank()) return ""
        return value.lowercase(Locale.ROOT)
            .replace(NON_ALNUM, " ")
            .trim()
            .replace(Regex("\\s+"), " ")
    }

    fun expectedStem(title: String, artist: String): String {
        val filename = DownloadStore.fileNameFor(
            Song(videoId = "", title = title, artist = artist, thumbnailUrl = null),
            "m4a",
        )
        return normalizeMatchToken(filename.substringBeforeLast('.'))
    }

    fun fileStem(song: Song, uriString: String): String {
        val pathSeg = runCatching { uriString.toUri().lastPathSegment }.getOrNull().orEmpty()
        val rawName = pathSeg.substringAfterLast('/').substringBeforeLast('.')
        val cleaned = rawName.replace(DEDUPE_SUFFIX, "").trim()
        return normalizeMatchToken(cleaned).ifBlank {
            expectedStem(song.title, song.artist)
        }
    }

    /**
     * Finds the best orphaned [SavedSongMetadata] candidate for a scanned file
     * on disk when no `BITCHORD_TRACK_META` tag is embedded in the audio bytes
     * (for instance, downloads saved by an older app build).
     */
    fun matchLegacyCandidate(
        diskSong: Song,
        diskUri: String,
        candidates: Collection<SavedSongMetadata>,
    ): SavedSongMetadata? {
        if (candidates.isEmpty()) return null
        val diskStem = fileStem(diskSong, diskUri)
        if (diskStem.isNotEmpty()) {
            val stemHits = candidates.filter { expectedStem(it.title, it.artist) == diskStem }
            if (stemHits.size == 1) return stemHits.first()
            if (stemHits.size > 1) {
                val nTitle = normalizeMatchToken(diskSong.title)
                val narrowed = stemHits.firstOrNull { normalizeMatchToken(it.title) == nTitle }
                if (narrowed != null) return narrowed
                return stemHits.first()
            }
        }
        val titleKey = normalizeMatchToken(diskSong.title)
        val artistKey = normalizeMatchToken(diskSong.artist)
        if (titleKey.isNotEmpty()) {
            val exact = candidates.filter {
                normalizeMatchToken(it.title) == titleKey &&
                    (artistKey.isEmpty() || normalizeMatchToken(it.artist) == artistKey)
            }
            if (exact.isNotEmpty()) return exact.first()
        }
        return null
    }

    fun mergeTagWithBackup(
        diskSong: Song,
        diskUri: String,
        tag: BitChordTrackMeta,
        backupMeta: SavedSongMetadata?,
    ): SavedSongMetadata {
        val nowSec = System.currentTimeMillis() / 1_000
        return SavedSongMetadata(
            videoId = tag.videoId,
            title = backupMeta?.title?.takeIf { it.isNotBlank() } ?: diskSong.title,
            artist = backupMeta?.artist?.takeIf { it.isNotBlank() } ?: diskSong.artist,
            thumbnailUrl = diskSong.thumbnailUrl
                ?: backupMeta?.thumbnailUrl
                ?: tag.thumbnailUrl,
            durationText = tag.durationText
                ?: backupMeta?.durationText
                ?: diskSong.durationText,
            albumName = tag.album
                ?: backupMeta?.albumName
                ?: diskSong.albumName,
            uri = diskUri,
            downloadFormat = tag.format
                ?: backupMeta?.downloadFormat
                ?: diskSong.downloadFormat,
            dateAddedSeconds = backupMeta?.dateAddedSeconds
                ?: diskSong.localDateAddedSeconds
                ?: nowSec,
            isAutoDownloaded = tag.auto || (backupMeta?.isAutoDownloaded == true),
            lyricsSource = tag.lyricsSource
                ?: backupMeta?.lyricsSource,
        )
    }

    fun SavedSongMetadata.toRestorableSong(): Song = Song(
        videoId = videoId,
        title = title,
        artist = artist,
        thumbnailUrl = thumbnailUrl,
        durationText = durationText,
        albumName = albumName,
    )

    internal data class DiskCandidate(
        val song: Song,
        val uriString: String,
        val tag: BitChordTrackMeta?,
    )

    suspend fun collectDiskCandidates(
        context: Context,
        knownValidUris: Set<String>,
    ): List<DiskCandidate> {
        val result = ArrayList<DiskCandidate>()
        val seenUris = HashSet<String>(knownValidUris)

        if (LocalMediaRepository.hasStoragePermission(context)) {
            val exported = runCatching { LocalMediaRepository.getDownloadedSongs(context) }.getOrDefault(emptyList())
            for (song in exported) {
                val uriStr = song.localUri ?: continue
                if (!seenUris.add(uriStr)) continue
                val tag = DownloadTrackTag.readFromUri(context, uriStr.toUri())
                result += DiskCandidate(song = song, uriString = uriStr, tag = tag)
            }
        }

        // Also scan app-private fallback storage (e.g. WebM files / HLS packages if restored via OS backup)
        val privateDir = File(context.filesDir, "downloads")
        if (privateDir.isDirectory) {
            privateDir.listFiles()?.forEach { entry ->
                val targetFile = when {
                    entry.isFile && entry.extension.lowercase(Locale.ROOT) in setOf("m4a", "flac", "webm") -> entry
                    entry.isDirectory -> File(entry, "playlist.m3u8").takeIf { it.isFile }
                    else -> null
                } ?: return@forEach
                val uri = Uri.fromFile(targetFile)
                val uriStr = uri.toString()
                if (!seenUris.add(uriStr)) return@forEach
                val tag = if (targetFile.extension.lowercase(Locale.ROOT) in setOf("m4a", "flac", "webm")) {
                    DownloadTrackTag.readFromUri(context, uri)
                } else {
                    null
                }
                val diskSong = songFromPrivateFile(context, targetFile, uriStr, tag)
                result += DiskCandidate(song = diskSong, uriString = uriStr, tag = tag)
            }
        }
        return result
    }

    private fun songFromPrivateFile(
        context: Context,
        file: File,
        uriStr: String,
        tag: BitChordTrackMeta?,
    ): Song {
        var title = file.nameWithoutExtension
        var artist = ""
        var album: String? = tag?.album
        runCatching {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, uriStr.toUri())
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let { artist = it }
                if (album.isNullOrBlank()) {
                    album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }
                }
            } finally {
                mmr.release()
            }
        }
        return Song(
            videoId = tag?.videoId?.takeIf { it.isNotBlank() } ?: "local_file_${file.name.hashCode()}",
            title = title,
            artist = artist,
            albumName = album,
            durationText = tag?.durationText,
            thumbnailUrl = tag?.thumbnailUrl,
            localUri = uriStr,
            downloadFormat = tag?.format,
            localDateAddedSeconds = file.lastModified().takeIf { it > 0 }?.div(1_000),
            localDateModifiedSeconds = file.lastModified().takeIf { it > 0 }?.div(1_000),
        )
    }
}
