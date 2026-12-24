package com.music.bitchord

import com.music.bitchord.data.lyrics.EmbeddedLyrics
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.stats.Backup
import com.music.bitchord.download.BitChordTrackMeta
import com.music.bitchord.download.DownloadBackupSnapshot
import com.music.bitchord.download.DownloadRecoveryCoordinator
import com.music.bitchord.download.DownloadTrackTag
import com.music.bitchord.download.FlacTagger
import com.music.bitchord.download.Mp4Tagger
import com.music.bitchord.download.SavedCollection
import com.music.bitchord.download.SavedSongMetadata
import com.music.bitchord.download.WebmTagger
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadRecoveryTest {

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        val size = out.size
        out[0] = (size ushr 24).toByte()
        out[1] = (size ushr 16).toByte()
        out[2] = (size ushr 8).toByte()
        out[3] = size.toByte()
        type.toByteArray(Charsets.ISO_8859_1).copyInto(out, 4)
        payload.copyInto(out, 8)
        return out
    }

    private fun u32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )

    private fun buildFakeMp4(mdatPayload: ByteArray): ByteArray {
        val ftyp = box("ftyp", ByteArray(8))
        val stcoPayload = ByteArray(12).apply { this[7] = 1 }
        val moovPlaceholder = box("moov", box("trak", box("mdia", box("minf", box("stbl", box("stco", stcoPayload))))))
        u32(ftyp.size + moovPlaceholder.size + 8).copyInto(stcoPayload, 8)
        val moov = box("moov", box("trak", box("mdia", box("minf", box("stbl", box("stco", stcoPayload))))))
        return ftyp + moov + box("mdat", mdatPayload)
    }

    private fun buildFakeFlac(): ByteArray {
        val streamInfo = ByteArray(34) { 1 }
        val header = byteArrayOf(0x80.toByte(), 0, 0, streamInfo.size.toByte())
        return "fLaC".toByteArray(Charsets.US_ASCII) + header + streamInfo + byteArrayOf(0xFF.toByte(), 0xF8.toByte())
    }

    private fun buildFakeWebm(): ByteArray {
        val ebml = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x84.toByte(), 0, 0, 0, 0)
        val segmentId = byteArrayOf(0x18, 0x53.toByte(), 0x80.toByte(), 0x67)
        val unknownSize = byteArrayOf(0x01) + ByteArray(7) { 0xFF.toByte() }
        return ebml + segmentId + unknownSize + ByteArray(12) { 0x11 }
    }

    @Test
    fun mp4FlacWebm_roundTripTrackMetaAlongsideWordLyrics() {
        val song = Song(
            videoId = "abc123XYZ00",
            title = "まみむめMotor Girl",
            artist = "天王寺璃奈",
            albumName = "SUMMER WARNING",
            durationText = "2:54",
            thumbnailUrl = "https://example.com/thumb.jpg",
        )
        val metaJson = DownloadTrackTag.buildForTrack(
            asked = song,
            fetched = song,
            isAutoDownloaded = true,
            downloadFormat = "FLAC",
            lyricsSource = "PetitLyrics",
        )
        val lrc = "[00:01.00]La la la"
        val wordLrc = "[00:01.00]<00:01.00>La <00:01.40>la"

        val mp4Tagged = Mp4Tagger.tag(
            buildFakeMp4(ByteArray(16) { 2 }),
            song.title, song.artist, song.albumName, lrc, null, false,
            wordLyrics = wordLrc,
            trackMeta = metaJson,
        )
        val flacTagged = FlacTagger.tag(
            buildFakeFlac(),
            song.title, song.artist, song.albumName, lrc, null, "image/jpeg",
            wordLyrics = wordLrc,
            trackMeta = metaJson,
        )
        val webmTagged = WebmTagger.tag(
            buildFakeWebm(),
            song.title, song.artist, song.albumName, lrc, null, "image/jpeg",
            wordLyrics = wordLrc,
            trackMeta = metaJson,
        )

        listOf("MP4" to mp4Tagged, "FLAC" to flacTagged, "WebM" to webmTagged).forEach { (kind, bytes) ->
            val decoded = DownloadTrackTag.readFromBytes(bytes)
            assertNotNull("$kind should carry BitChordTrackMeta", decoded)
            assertEquals("abc123XYZ00", decoded!!.videoId)
            assertTrue("$kind auto flag", decoded.auto)
            assertEquals("FLAC", decoded.format)
            assertEquals("PetitLyrics", decoded.lyricsSource)
            assertEquals("SUMMER WARNING", decoded.album)
            assertEquals("2:54", decoded.durationText)

            val embeddedLyrics = EmbeddedLyrics.fromBytes(bytes)
            assertEquals(wordLrc, embeddedLyrics)
        }
    }

    @Test
    fun shouldForgetUnreadableUri_protectsContentUriWithoutPermission() {
        assertFalse(DownloadRecoveryCoordinator.shouldForgetUnreadableScheme("content", hasStoragePermission = false))
        assertTrue(DownloadRecoveryCoordinator.shouldForgetUnreadableScheme("content", hasStoragePermission = true))
        assertTrue(DownloadRecoveryCoordinator.shouldForgetUnreadableScheme("file", hasStoragePermission = false))
    }

    @Test
    fun legacyCandidateMatcher_relinksByFilenameAndTitleArtist() {
        val candidate = SavedSongMetadata(
            videoId = "vid_japanese_01",
            title = "Start!! True dreams",
            artist = "Liella!",
            albumName = "Start!! True dreams",
            uri = "content://media/external/audio/media/10",
            isAutoDownloaded = true,
            lyricsSource = "Musixmatch",
        )
        val diskSong = Song(
            videoId = "local_media_999",
            title = "Start!! True dreams",
            artist = "Liella!",
            thumbnailUrl = null,
            localUri = "content://media/external/audio/media/999",
        )
        val matched = DownloadRecoveryCoordinator.matchLegacyCandidate(
            diskSong = diskSong,
            diskUri = "content://media/external/audio/media/999",
            candidates = listOf(candidate),
        )
        assertEquals("vid_japanese_01", matched?.videoId)
        assertTrue(matched?.isAutoDownloaded == true)
    }

    @Test
    fun backupFile_backwardCompatibleWithAndWithoutDownloadsSnapshot() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val snapshot = DownloadBackupSnapshot(
            saved = mapOf("v1" to "content://media/external/audio/media/10"),
            metadata = mapOf(
                "v1" to SavedSongMetadata(
                    videoId = "v1",
                    title = "Song 1",
                    artist = "Artist 1",
                    uri = "content://media/external/audio/media/10",
                    isAutoDownloaded = true,
                    lyricsSource = "PetitLyrics",
                ),
            ),
            collections = mapOf(
                "VLPL123" to SavedCollection(id = "VLPL123", title = "My Playlist", playlist = true, videoIds = listOf("v1")),
            ),
            autoDownloadedIds = listOf("v1"),
            autoTargetIds = listOf("v1"),
        )
        val backup = Backup.BackupFile(
            versionName = "1.11.1",
            exportedAt = "2026-12-24T00:00:00Z",
            downloads = snapshot,
        )
        val encoded = json.encodeToString(Backup.BackupFile.serializer(), backup)
        val decoded = json.decodeFromString(Backup.BackupFile.serializer(), encoded)
        val decodedDownloads = decoded.downloads!!
        assertEquals("v1", decodedDownloads.autoDownloadedIds.single())
        assertEquals("PetitLyrics", decodedDownloads.metadata["v1"]?.lyricsSource)

        val legacyJson = """{"app":"bitchord","version":1,"versionName":"1.10.0","exportedAt":"2026-10-01"}"""
        val decodedLegacy = json.decodeFromString(Backup.BackupFile.serializer(), legacyJson)
        assertEquals(null, decodedLegacy.downloads)
    }
}
