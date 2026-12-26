package com.music.bitchord.download

import android.content.Context
import android.net.Uri
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.lyrics.EmbeddedLyrics
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsRepository
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Bulk and per-track lyrics refresher for already-downloaded songs.
 *
 * Refetches ONLY the lyrics (zero audio re-download!) according to the user's current
 * [AppSettings.lyricsSourceOrder], [AppSettings.lyricsSources], and
 * [AppSettings.prioritizeSyllableSync], then saves them via [DownloadedLyricsStore]
 * and updates [Downloads.recordLyricsSource].
 */
object DownloadedLyricsRefresher {

    private const val TAG = "BitChord"
    private const val PER_TRACK_TIMEOUT_MS = 25_000L
    private const val CONCURRENCY = 3

    enum class Mode {
        /** Only re-fetch tracks whose saved lyrics don't already satisfy the current priority order / sync quality. */
        UPGRADE_TO_PRIORITY,

        /** Re-fetch lyrics for every downloaded song in the current Settings priority order. */
        ALL,
    }

    data class Progress(
        val running: Boolean = false,
        val mode: Mode = Mode.UPGRADE_TO_PRIORITY,
        val total: Int = 0,
        val processed: Int = 0,
        val updated: Int = 0,
        val skipped: Int = 0,
        val failed: Int = 0,
        val currentTitle: String = "",
        val finishedSummary: String? = null,
    ) {
        val fraction: Float
            get() = if (total <= 0) 0f else (processed.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }

    internal data class SavedLyricsSnapshot(
        val sourceLabel: String?,
        val isSynced: Boolean,
        val isWordSynced: Boolean,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    /**
     * Pure eligibility check for [Mode.UPGRADE_TO_PRIORITY].
     *
     * Returns `true` if the track should be re-queried against the network under the
     * listener's current settings, or `false` if its saved lyrics already satisfy them.
     */
    internal fun needsRefresh(
        saved: SavedLyricsSnapshot?,
        enabledSources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
    ): Boolean {
        val sequence = effectiveSequence(enabledSources, order)
        if (sequence.isEmpty()) return false
        if (saved == null || !saved.isSynced) return true

        val currentSource = findSourceByLabel(saved.sourceLabel) ?: return true
        val currentIdx = sequence.indexOf(currentSource)
        if (currentIdx < 0) return true // Saved source is now disabled or hidden

        if (prioritizeSyllableSync) {
            if (!saved.isWordSynced) {
                // Any enabled word-capable provider might supply syllable/word sync.
                if (sequence.any { it.wordSynced }) return true
                // Otherwise only refresh if a higher-priority source exists ahead of it.
                return currentIdx > 0
            }
            // Already word-synced: only refresh if a higher-priority word-capable source exists ahead of it.
            return sequence.take(currentIdx).any { it.wordSynced }
        }

        // Strict priority order mode: only satisfied if already from the #1 enabled source.
        return currentIdx > 0
    }

    /**
     * Decides whether a freshly fetched [candidate] should replace [saved] lyrics.
     *
     * Never downgrades existing synced lyrics to unsynced plain text (protects against
     * transient network errors or provider misses wiping synced lyrics).
     */
    internal fun shouldReplace(
        mode: Mode,
        saved: SavedLyricsSnapshot?,
        candidateSource: LyricsSource,
        candidateLines: List<LyricLine>,
        enabledSources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
    ): Boolean {
        if (candidateLines.none { it.text.isNotBlank() }) return false
        val candSynced = EmbeddedLyrics.isSynced(candidateLines)
        val candWordSynced = candidateLines.any { it.isWordSynced }

        if (saved == null) return true
        // Never downgrade synced lyrics to unsynced plain text.
        if (saved.isSynced && !candSynced) return false
        if (mode == Mode.ALL) {
            // In force-refresh mode, replace whenever synced-ness is preserved or improved.
            return true
        }

        // UPGRADE_TO_PRIORITY mode: replace only if strictly better or saved source was unknown/disabled.
        if (!saved.isSynced && candSynced) return true
        val sequence = effectiveSequence(enabledSources, order)
        val savedSource = findSourceByLabel(saved.sourceLabel)
        val savedIdx = savedSource?.let(sequence::indexOf) ?: Int.MAX_VALUE
        val candIdx = sequence.indexOf(candidateSource).takeIf { it >= 0 } ?: Int.MAX_VALUE

        if (savedSource == null || savedIdx == Int.MAX_VALUE) return true
        if (prioritizeSyllableSync) {
            if (!saved.isWordSynced && candWordSynced) return true
            if (saved.isWordSynced && !candWordSynced) return false
        }
        return candIdx < savedIdx
    }

    internal fun effectiveSequence(
        enabledSources: Set<LyricsSource>,
        order: List<LyricsSource>,
    ): List<LyricsSource> = (order + LyricsSource.offered)
        .distinct()
        .filter { it in enabledSources && !it.hidden }

    internal fun findSourceByLabel(label: String?): LyricsSource? {
        val clean = label?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return LyricsSource.entries.firstOrNull {
            it.label.equals(clean, ignoreCase = true) || it.name.equals(clean, ignoreCase = true)
        }
    }

    /** Starts a background bulk refresh across all downloaded songs. */
    fun start(context: Context, mode: Mode) {
        if (activeJob?.isActive == true) return
        val app = context.applicationContext
        // Update state synchronously on the caller's thread so the UI immediately
        // switches to a progress indicator without waiting on disk/MediaStore scans.
        _progress.value = Progress(
            running = true,
            mode = mode,
            total = 0,
            processed = 0,
            updated = 0,
            skipped = 0,
            failed = 0,
            currentTitle = "ダウンロード済み曲を確認中...",
            finishedSummary = null,
        )
        activeJob = scope.launch {
            runBulk(app, mode)
        }
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        _progress.update { current ->
            if (!current.running) current
            else current.copy(
                running = false,
                currentTitle = "",
                finishedSummary = "中止しました（更新: ${current.updated}曲 / スキップ: ${current.skipped}曲）",
            )
        }
    }

    fun clearFinishedSummary() {
        _progress.update { if (it.running) it else it.copy(finishedSummary = null) }
    }

    /** Persists a manually chosen provider's lyrics onto a downloaded track. */
    suspend fun saveManualSelection(
        context: Context,
        videoId: String,
        localUri: String,
        result: LyricsRepository.Result,
    ): Boolean = withContext(Dispatchers.IO) {
        val embeddable = DownloadedLyricsStore.formatEmbeddable(result.source, result.lines)
            ?: return@withContext false
        val saved = DownloadedLyricsStore.write(context.applicationContext, localUri, embeddable)
        if (saved) {
            Downloads.recordLyricsSource(videoId, localUri, result.source.label)
        }
        saved
    }

    private suspend fun runBulk(app: Context, mode: Mode) {
        try {
            val enabled = AppSettings.lyricsSources.value
            val order = AppSettings.lyricsSourceOrder.value
            val prioritizeSyllable = AppSettings.prioritizeSyllableSync.value
            if (!AppSettings.syncedLyrics.value || enabled.isEmpty()) {
                _progress.value = Progress(
                    running = false,
                    mode = mode,
                    finishedSummary = "歌詞の取得元が有効になっていません",
                )
                return
            }

            // Use the fast in-memory metadata snapshot first so we don't freeze for
            // seconds on a full MediaStore scan before showing track-by-track progress;
            // fall back to getDownloadedSongs() only if the snapshot is empty.
            val songs = Downloads.currentDownloadedSongsSnapshot()
                .ifEmpty { Downloads.getDownloadedSongs(app) }
            if (songs.isEmpty()) {
                _progress.value = Progress(
                    running = false,
                    mode = mode,
                    finishedSummary = "ダウンロード済みの曲がありません",
                )
                return
            }

            _progress.value = Progress(
                running = true,
                mode = mode,
                total = songs.size,
                processed = 0,
                updated = 0,
                skipped = 0,
                failed = 0,
                currentTitle = songs.first().title,
                finishedSummary = null,
            )

            val semaphore = Semaphore(CONCURRENCY)
            coroutineScope {
                for (song in songs) {
                    launch {
                        semaphore.withPermit {
                            processOne(app, song, mode, enabled, order, prioritizeSyllable)
                        }
                    }
                }
            }
            val finalState = _progress.value
            val summary = buildString {
                append("完了: ${finalState.updated}曲を更新")
                if (finalState.skipped > 0) append(" / ${finalState.skipped}曲はそのまま")
                if (finalState.failed > 0) append(" / ${finalState.failed}曲は未取得")
            }
            _progress.update {
                it.copy(
                    running = false,
                    currentTitle = "",
                    finishedSummary = summary,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "bulk downloaded lyrics refresh failed: ${e.message}")
            _progress.update {
                it.copy(
                    running = false,
                    currentTitle = "",
                    finishedSummary = "エラーが発生しました: ${e.message ?: "不明"}",
                )
            }
        } finally {
            activeJob = null
        }
    }

    private suspend fun processOne(
        app: Context,
        song: Song,
        mode: Mode,
        enabledSources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
    ) {
        val localUri = song.localUri
        if (localUri.isNullOrBlank() || !DownloadStore.exists(app, Uri.parse(localUri))) {
            _progress.update { it.copy(processed = it.processed + 1, skipped = it.skipped + 1) }
            return
        }
        _progress.update { it.copy(currentTitle = song.title) }

        val existing = EmbeddedLyrics.forUriWithSource(app, localUri)
        val savedSnapshot = existing?.let { loaded ->
            SavedLyricsSnapshot(
                sourceLabel = loaded.sourceLabel ?: Downloads.savedLyricsSourceFor(song.videoId, localUri),
                isSynced = EmbeddedLyrics.isSynced(loaded.lines),
                isWordSynced = loaded.lines.any { it.isWordSynced },
            )
        }

        if (mode == Mode.UPGRADE_TO_PRIORITY &&
            !needsRefresh(savedSnapshot, enabledSources, order, prioritizeSyllableSync)
        ) {
            _progress.update { it.copy(processed = it.processed + 1, skipped = it.skipped + 1) }
            return
        }

        LyricsRepository.clearCacheForTrack(song.videoId)
        val found = try {
            withTimeoutOrNull(PER_TRACK_TIMEOUT_MS) {
                LyricsRepository.lyrics(
                    videoId = song.videoId,
                    title = song.title,
                    artist = song.artist,
                    durationMs = song.durationMillis(),
                    album = song.albumName,
                    sources = enabledSources,
                    order = order,
                    prioritizeSyllableSync = prioritizeSyllableSync,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "lyrics refresh failed for ${song.videoId}: ${e.message}")
            null
        }

        if (found == null) {
            _progress.update { it.copy(processed = it.processed + 1, failed = it.failed + 1) }
            return
        }

        val shouldWrite = shouldReplace(
            mode = mode,
            saved = savedSnapshot,
            candidateSource = found.source,
            candidateLines = found.lines,
            enabledSources = enabledSources,
            order = order,
            prioritizeSyllableSync = prioritizeSyllableSync,
        )
        if (!shouldWrite) {
            _progress.update { it.copy(processed = it.processed + 1, skipped = it.skipped + 1) }
            return
        }

        val embeddable = DownloadedLyricsStore.formatEmbeddable(found.source, found.lines)
        val ok = embeddable != null && DownloadedLyricsStore.write(app, localUri, embeddable)
        if (ok) {
            Downloads.recordLyricsSource(song.videoId, localUri, found.source.label)
            _progress.update { it.copy(processed = it.processed + 1, updated = it.updated + 1) }
        } else {
            _progress.update { it.copy(processed = it.processed + 1, failed = it.failed + 1) }
        }
    }
}
