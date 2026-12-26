package com.music.bitchord.download

import android.content.Context
import android.net.Uri
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.lyrics.toEnhancedLrc
import com.music.bitchord.data.lyrics.toLrc
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.File
import java.security.MessageDigest

/**
 * Durable sidecar store for refreshed/overridden lyrics of downloaded tracks.
 *
 * Updating audio container bytes in-place for every downloaded track is fragile:
 * `Mp4Tagger` and `WebmTagger` append new tag blocks (leaving older atoms earlier in
 * the file), and Android 11+ Scoped Storage can deny direct write-back on `content://`
 * MediaStore URIs from previous installs. Storing refreshed lyrics as an atomic UTF-8
 * `.lrc` sidecar under `filesDir/downloaded-lyrics/` keyed by the track's saved URI
 * hash lets [com.music.bitchord.data.lyrics.EmbeddedLyrics] serve the updated lyrics
 * instantaneously across the player, PlaybackService, widgets, and LockScreenPlayer
 * without ever touching or re-downloading the audio file.
 *
 * For offline HLS/DASH packages (`playlist.m3u8`), this also updates the package's
 * sibling `lyrics.lrc` so the directory stays self-contained.
 */
object DownloadedLyricsStore {

    private const val TAG = "BitChord"
    private const val DIR_NAME = "downloaded-lyrics"
    private const val MAX_LRC_BYTES = 512 * 1024
    private const val MAX_LRC_CHARS = 64_000

    private val writeLock = Any()

    private val _updatedUris = MutableSharedFlow<String>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val updatedUris: SharedFlow<String> = _updatedUris.asSharedFlow()

    /** Reads a saved override `.lrc` for [uriString], or null if none exists. */
    fun read(context: Context, uriString: String?): String? {
        if (uriString.isNullOrBlank()) return null
        val file = sidecarFile(context, uriString)
        if (!file.isFile || file.length() !in 1..MAX_LRC_BYTES.toLong()) return null
        return runCatching { file.readText(Charsets.UTF_8) }
            .onFailure { Log.d(TAG, "could not read downloaded lyrics override: ${it.message}") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    /** Formats [lines] + [source] into an embeddable `[by:<source>]` LRC/A2-LRC pair. */
    internal fun formatEmbeddable(source: LyricsSource, lines: List<LyricLine>): LyricsTag.Embeddable? {
        if (lines.none { it.text.isNotBlank() }) return null
        val lrc = lines.toLrc()
        if (lrc.isBlank() || lrc.length > MAX_LRC_CHARS) return null
        val enhanced = lines.toEnhancedLrc().takeIf {
            it.isNotBlank() && it.length <= MAX_LRC_CHARS * 2
        }
        val sourceLabel = source.label
        val taggedPlain = LyricsTag.withSourceHeader(lrc, sourceLabel, MAX_LRC_CHARS)
        val taggedEnhanced = enhanced?.let { LyricsTag.withSourceHeader(it, sourceLabel, MAX_LRC_CHARS * 2) }
        return LyricsTag.Embeddable(plain = taggedPlain, enhanced = taggedEnhanced, source = source)
    }

    /**
     * Atomically saves [embeddable] as the lyrics for the downloaded track at [uriString],
     * preferring the word-timed A2 form when available, and also updates sibling `lyrics.lrc`
     * for offline HLS/DASH packages (`playlist.m3u8`).
     */
    internal fun write(context: Context, uriString: String, embeddable: LyricsTag.Embeddable): Boolean {
        val text = (embeddable.enhanced ?: embeddable.plain).takeIf { it.isNotBlank() } ?: return false
        return writeRaw(context, uriString, text)
    }

    internal fun writeRaw(context: Context, uriString: String, rawLrc: String): Boolean {
        if (uriString.isBlank() || rawLrc.isBlank()) return false
        val target = sidecarFile(context, uriString)
        val wrote = runCatching {
            synchronized(writeLock) {
                val dir = target.parentFile ?: return@synchronized false
                if (!dir.exists() && !dir.mkdirs()) return@synchronized false
                val temp = File(dir, ".${target.name}-${System.nanoTime()}.part")
                try {
                    temp.writeText(rawLrc, Charsets.UTF_8)
                    if (!temp.renameTo(target)) {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                    }
                } finally {
                    if (temp.exists()) temp.delete()
                }
                true
            }
        }.onFailure {
            Log.w(TAG, "could not persist downloaded lyrics override for $uriString: ${it.message}")
        }.getOrDefault(false)

        if (wrote) {
            updateOfflinePackageSidecarIfApplicable(uriString, rawLrc)
            _updatedUris.tryEmit(uriString)
        }
        return wrote
    }

    /** Removes any stored lyrics override for [uriString] when a download is deleted. */
    fun deleteForUri(context: Context, uriString: String?) {
        if (uriString.isNullOrBlank()) return
        val target = sidecarFile(context, uriString)
        val deleted = runCatching {
            synchronized(writeLock) {
                if (target.isFile) target.delete() else false
            }
        }.getOrDefault(false)
        if (deleted) {
            _updatedUris.tryEmit(uriString)
        }
    }

    /** Removes sidecar files whose download URI is no longer referenced. */
    fun reclaimOrphaned(context: Context, referencedUris: Set<String>): Int {
        val dir = File(context.filesDir, DIR_NAME)
        val files = dir.listFiles() ?: return 0
        val keepNames = referencedUris.mapTo(HashSet()) { fileNameForUri(it) }
        var removed = 0
        for (file in files) {
            if (file.isFile && file.name.endsWith(".lrc") && file.name !in keepNames) {
                if (file.delete()) removed++
            }
        }
        return removed
    }

    private fun updateOfflinePackageSidecarIfApplicable(uriString: String, rawLrc: String) {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return
        if (uri.scheme != "file") return
        val playlist = uri.path?.let(::File)?.takeIf { it.name.endsWith(".m3u8", ignoreCase = true) } ?: return
        val dir = playlist.parentFile?.takeIf { it.isDirectory } ?: return
        val sidecar = File(dir, "lyrics.lrc")
        runCatching {
            val temp = File(dir, ".lyrics-${System.nanoTime()}.part")
            try {
                temp.writeText(rawLrc, Charsets.UTF_8)
                if (!temp.renameTo(sidecar)) {
                    temp.copyTo(sidecar, overwrite = true)
                    temp.delete()
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
        }.onFailure {
            Log.d(TAG, "could not update offline package lyrics.lrc: ${it.message}")
        }
    }

    internal fun fileNameForUri(uriString: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(uriString.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return "$hash.lrc"
    }

    private fun sidecarFile(context: Context, uriString: String): File =
        File(File(context.filesDir, DIR_NAME), fileNameForUri(uriString))
}
