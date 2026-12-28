package com.music.bitchord.download

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.core.content.ContextCompat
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    private const val PER_TRACK_TIMEOUT_MS = 50_000L
    private const val CONCURRENCY = 2
    private const val NETWORK_WAIT_MAX_MS = 12_000L
    private const val NETWORK_POLL_MS = 1_000L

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
    private val runCounter = AtomicLong(0L)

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

    /** Starts a background bulk refresh across all downloaded songs inside a foreground service. */
    fun start(context: Context, mode: Mode) {
        if (activeJob?.isActive == true) return
        val app = context.applicationContext
        val runId = runCounter.incrementAndGet()
        BulkLyricsRefreshService.clearSummaryNotification(app)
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
        val serviceIntent = Intent(app, BulkLyricsRefreshService::class.java)
            .putExtra(BulkLyricsRefreshService.EXTRA_MODE, mode.name)
            .putExtra(BulkLyricsRefreshService.EXTRA_RUN_ID, runId)
        val startedService = runCatching {
            ContextCompat.startForegroundService(app, serviceIntent)
            true
        }.onFailure {
            Log.w(TAG, "could not start BulkLyricsRefreshService: ${it.message}")
        }.getOrDefault(false)
        if (!startedService) {
            ensureRunningFromService(app, mode, runId)
        }
    }

    /**
     * Launches [runBulk] if it is not already running for [expectedRunId].
     * Called directly from [BulkLyricsRefreshService.onStartCommand] once the
     * foreground service notification and wake/wifi locks are active.
     */
    internal fun ensureRunningFromService(context: Context, mode: Mode, expectedRunId: Long) {
        if (activeJob?.isActive == true) return
        if (!_progress.value.running) return
        if (expectedRunId > 0L && expectedRunId != runCounter.get()) return
        val app = context.applicationContext
        activeJob = scope.launch {
            runBulk(app, mode)
        }
    }

    fun cancel() {
        runCounter.incrementAndGet()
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
            val sawOffline = AtomicBoolean(false)
            coroutineScope {
                for (song in songs) {
                    launch {
                        semaphore.withPermit {
                            processOne(app, song, mode, enabled, order, prioritizeSyllable, sawOffline)
                        }
                    }
                }
            }
            val finalState = _progress.value
            val summary = formatSummary(finalState, sawOffline = sawOffline.get())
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

    internal fun formatSummary(state: Progress, sawOffline: Boolean): String = buildString {
        append("完了: ${state.updated}曲を更新")
        if (state.skipped > 0) append(" / ${state.skipped}曲はそのまま")
        if (state.failed > 0) {
            append(" / ${state.failed}曲は未取得")
            if (sawOffline) append("（通信圏外またはバックグラウンド制限）")
        }
    }

    private suspend fun processOne(
        app: Context,
        song: Song,
        mode: Mode,
        enabledSources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        sawOffline: AtomicBoolean,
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

        awaitNetworkIfTemporarilyUnavailable(app)
        var (found, timedOut) = fetchTrackLyrics(song, enabledSources, order, prioritizeSyllableSync)
        if (found == null && (timedOut || !isNetworkConnected(app))) {
            awaitNetworkIfTemporarilyUnavailable(app)
            if (isNetworkConnected(app)) {
                delay(1_000L)
                val retry = fetchTrackLyrics(song, enabledSources, order, prioritizeSyllableSync)
                found = retry.first
            }
        }
        if (found == null && !isNetworkConnected(app)) {
            sawOffline.set(true)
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

    private suspend fun fetchTrackLyrics(
        song: Song,
        enabledSources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
    ): Pair<LyricsRepository.Result?, Boolean> {
        LyricsRepository.clearCacheForTrack(song.videoId)
        return try {
            var completedNormally = false
            val result = withTimeoutOrNull(PER_TRACK_TIMEOUT_MS) {
                LyricsRepository.lyrics(
                    videoId = song.videoId,
                    title = song.title,
                    artist = song.artist,
                    durationMs = song.durationMillis(),
                    album = song.albumName,
                    sources = enabledSources,
                    order = order,
                    prioritizeSyllableSync = prioritizeSyllableSync,
                ).also { completedNormally = true }
            }
            result to !completedNormally
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "lyrics refresh failed for ${song.videoId}: ${e.message}")
            null to false
        }
    }

    private suspend fun awaitNetworkIfTemporarilyUnavailable(app: Context) {
        if (isNetworkConnected(app)) return
        var waited = 0L
        while (waited < NETWORK_WAIT_MAX_MS) {
            delay(NETWORK_POLL_MS)
            waited += NETWORK_POLL_MS
            if (isNetworkConnected(app)) return
        }
    }

    private fun isNetworkConnected(app: Context): Boolean = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)
}
