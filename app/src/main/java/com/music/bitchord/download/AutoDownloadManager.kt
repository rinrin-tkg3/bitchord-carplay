package com.music.bitchord.download

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.OfflinePlaylists
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.AutoDownloadQuality
import com.music.bitchord.data.settings.AutoDownloadTarget
import com.music.bitchord.data.settings.DownloadQuality
import com.music.bitchord.data.spotify.LocalPlaylistStore
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.ReplayPeriod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Manual-only, Wi-Fi-guarded Smart Download manager.
 *
 * Unlike the legacy automatic background worker (which could wake up during network
 * handovers and consume mobile data, or saturate Wi-Fi in the background), Smart Download
 * ONLY executes when the user explicitly taps the download button AND passes a strict
 * real-time Wi-Fi check.
 *
 * If Wi-Fi drops at any point while collecting tracks or while queued Smart Downloads are
 * still downloading, all pending/running Smart Downloads are cancelled immediately.
 */
object AutoDownloadManager {

    private const val TAG = "AutoDownloadManager"
    private const val PERIODIC_WORK = "auto_download_top_songs"
    private const val ONE_OFF_WORK = "auto_download_top_songs_now"
    private const val PREFS = "bitchord_auto_download"
    private const val KEY_LAST_SYNC = "last_sync_time"
    private const val KEY_AUTO_DOWNLOADED_IDS = "auto_downloaded_ids"
    private const val KEY_QUEUED_IDS = "queued_auto_download_ids"
    private const val KEY_LAST_TARGET_IDS = "last_target_ids"

    data class WifiGuardResult(
        val allowed: Boolean,
        val title: String,
        val reason: String,
    )

    sealed class SmartDownloadRunState {
        data object Idle : SmartDownloadRunState()
        data class Collecting(val stage: String) : SmartDownloadRunState()
        data class Downloading(val queued: Int, val total: Int, val currentTitle: String) : SmartDownloadRunState()
        data class Completed(val queued: Int, val alreadySaved: Int, val skippedByLimit: Int) : SmartDownloadRunState()
        data class BlockedNotWifi(val title: String, val reason: String) : SmartDownloadRunState()
        data class AbortedNotWifi(val reason: String) : SmartDownloadRunState()
        data object Cancelled : SmartDownloadRunState()
        data class Error(val message: String) : SmartDownloadRunState()
    }

    private val syncMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _autoDownloadedIds = MutableStateFlow<Set<String>>(emptySet())
    val autoDownloadedIds: StateFlow<Set<String>> = _autoDownloadedIds.asStateFlow()

    private val _runState = MutableStateFlow<SmartDownloadRunState>(SmartDownloadRunState.Idle)
    val runState: StateFlow<SmartDownloadRunState> = _runState.asStateFlow()

    private val queuedAutoDownloadIds = ConcurrentHashMap.newKeySet<String>()
    private val lastTargetIds = ConcurrentHashMap.newKeySet<String>()

    private var appContext: Context? = null
    private var manualSyncJob: Job? = null
    private var activeWifiCallback: ConnectivityManager.NetworkCallback? = null

    fun init(app: Application) {
        appContext = app

        // Cancel any legacy automatic WorkManager tasks from older versions immediately.
        cancelLegacyWork(app)

        // Restore saved auto-downloaded IDs and prune ones no longer existing on disk
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedSet = prefs.getStringSet(KEY_AUTO_DOWNLOADED_IDS, emptySet())?.toMutableSet() ?: mutableSetOf()
        val queuedSet = prefs.getStringSet(KEY_QUEUED_IDS, emptySet()) ?: emptySet()
        val targetSet = prefs.getStringSet(KEY_LAST_TARGET_IDS, emptySet()) ?: emptySet()
        queuedAutoDownloadIds.addAll(queuedSet)
        lastTargetIds.addAll(targetSet)

        // Incorporate ONLY songs genuinely marked isAutoDownloaded in persisted Downloads metadata
        // (never hijack manually downloaded songs merely because they appeared in lastTargetIds).
        Downloads.savedMetadata.value.values.forEach { meta ->
            if (meta.isAutoDownloaded && Downloads.verifiedSavedUri(meta.videoId) != null) {
                savedSet.add(meta.videoId)
            }
        }

        val validSet = savedSet.filter { id ->
            Downloads.verifiedSavedUri(id) != null ||
                Downloads.isPendingRestoreAutoDownload(id)
        }.toSet()
        _autoDownloadedIds.value = validSet
        if (validSet.size != savedSet.size) {
            prefs.edit().putStringSet(KEY_AUTO_DOWNLOADED_IDS, validSet).apply()
        }

        scope.launch {
            Downloads.savedMetadata.collect { metaMap ->
                val newAutoIds = mutableSetOf<String>()
                metaMap.values.forEach { meta ->
                    if (meta.isAutoDownloaded && Downloads.verifiedSavedUri(meta.videoId) != null) {
                        newAutoIds.add(meta.videoId)
                    }
                }
                if (newAutoIds.isNotEmpty()) {
                    val current = _autoDownloadedIds.value
                    if (!current.containsAll(newAutoIds)) {
                        _autoDownloadedIds.value = current + newAutoIds
                    }
                }
            }
        }

        // Release mid-download Wi-Fi watcher automatically once all Smart Download items finish
        scope.launch {
            DownloadSession.state.collect { state ->
                val hasActiveSmart = state.items.any { item ->
                    item.from == "AutoDownload" && !item.progress.settled
                }
                if (!hasActiveSmart && manualSyncJob?.isActive != true) {
                    unregisterWifiDropGuard()
                }
            }
        }
    }

    internal fun cancelLegacyWork(context: Context) {
        runCatching {
            val work = WorkManager.getInstance(context)
            work.cancelUniqueWork(PERIODIC_WORK)
            work.cancelUniqueWork(ONE_OFF_WORK)
        }
    }

    /**
     * Performs a strict real-time check against Android's [ConnectivityManager]
     * to guarantee that downloads only run over an unmetered Wi-Fi connection.
     */
    fun checkWifiGuard(context: Context): WifiGuardResult {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return WifiGuardResult(
                allowed = false,
                title = "ネットワーク状態を確認できません",
                reason = "通信環境を取得できなかったため、モバイルデータ消費防止のためダウンロードを停止しました。",
            )

        val active = cm.activeNetwork
            ?: return WifiGuardResult(
                allowed = false,
                title = "Wi-Fiに接続されていません",
                reason = "インターネット未接続です。Wi-Fiに接続してからスマートダウンロードを実行してください。",
            )

        val caps = cm.getNetworkCapabilities(active)
            ?: return WifiGuardResult(
                allowed = false,
                title = "Wi-Fi接続を確認できません",
                reason = "ネットワーク情報を取得できないため、モバイルデータ消費防止のため停止しました。",
            )

        val hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val linkIface = cm.getLinkProperties(active)?.interfaceName.orEmpty()
        val isHotspotIface = linkIface.startsWith("swlan") || linkIface.startsWith("ap") || linkIface.startsWith("wigig")

        // Fast path: standard unmetered Wi-Fi needs zero reflection or NetworkInterface syscalls!
        if (hasWifi && !hasCellular && hasInternet && isUnmetered && !isHotspotIface && !cm.isActiveNetworkMetered) {
            return WifiGuardResult(
                allowed = true,
                title = "Wi-Fi接続中（実行可能）",
                reason = "定額Wi-Fiネットワークに接続されています。モバイルデータは消費されません。",
            )
        }

        if (isHotspotIface || AppSettings.isHotspotOnCellular(context)) {
            return WifiGuardResult(
                allowed = false,
                title = "テザリング中（モバイル回線）のため停止しました",
                reason = "モバイルデータ回線を使用したテザリング（ホットスポット）が有効なため、ギガ消費を防ぐためダウンロードを中止しました。",
            )
        }

        if (!hasWifi || hasCellular || !hasInternet) {
            return WifiGuardResult(
                allowed = false,
                title = "Wi-Fiに接続されていません",
                reason = "現在モバイルデータ通信（4G/5G等）またはWi-Fi未接続の状態です。ギガ消費を防ぐためダウンロードを停止しました。自宅などのWi-Fiに接続してから再度実行してください。",
            )
        }

        return WifiGuardResult(
            allowed = false,
            title = "従量制Wi-Fiを検出したため停止しました",
            reason = "接続中のWi-Fiが従量制ネットワーク（他端末のテザリングやポケットWi-Fiの制限設定など）として認識されたため、ギガ消費を防ぐため停止しました。",
        )
    }

    /**
     * Explicit user-triggered Smart Download entry point.
     * Immediately verifies real-time Wi-Fi status before doing ANY network call.
     */
    fun startManualSync(context: Context): WifiGuardResult {
        val app = context.applicationContext
        val guard = checkWifiGuard(app)
        if (!guard.allowed) {
            _runState.value = SmartDownloadRunState.BlockedNotWifi(guard.title, guard.reason)
            return guard
        }

        if (manualSyncJob?.isActive == true) {
            return guard
        }

        registerWifiDropGuard(app)
        manualSyncJob = scope.launch {
            try {
                performManualSync(app)
            } catch (_: CancellationException) {
                if (_runState.value !is SmartDownloadRunState.AbortedNotWifi) {
                    _runState.value = SmartDownloadRunState.Cancelled
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Manual Smart Download failed: ${t.message}")
                _runState.value = SmartDownloadRunState.Error(t.message ?: "スマートダウンロード中にエラーが発生しました")
            }
        }
        return guard
    }

    fun cancelManualSync() {
        manualSyncJob?.cancel()
        manualSyncJob = null
        cancelPendingAutoDownloads()
        unregisterWifiDropGuard()
        _runState.value = SmartDownloadRunState.Cancelled
    }

    fun resetRunState() {
        val cur = _runState.value
        if (cur !is SmartDownloadRunState.Collecting && cur !is SmartDownloadRunState.Downloading) {
            _runState.value = SmartDownloadRunState.Idle
        }
    }

    private fun registerWifiDropGuard(context: Context) {
        unregisterWifiDropGuard()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                verifyStillOnWifi(context)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                verifyStillOnWifi(context)
            }
        }
        activeWifiCallback = callback
        runCatching { cm.registerDefaultNetworkCallback(callback) }
    }

    private fun unregisterWifiDropGuard() {
        val cb = activeWifiCallback ?: return
        activeWifiCallback = null
        val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun verifyStillOnWifi(context: Context) {
        val guard = checkWifiGuard(context)
        if (!guard.allowed) {
            Log.w(TAG, "Wi-Fi lost during Smart Download (${guard.title}); aborting immediately!")
            manualSyncJob?.cancel()
            manualSyncJob = null
            cancelPendingAutoDownloads()
            unregisterWifiDropGuard()
            _runState.value = SmartDownloadRunState.AbortedNotWifi(guard.reason)
        }
    }

    fun isHotspotActive(context: Context): Boolean = AppSettings.isHotspotActive(context)

    fun cancelPendingAutoDownloads() {
        val autoDownloadIds = DownloadSession.state.value.items
            .filter { it.from == "AutoDownload" || queuedAutoDownloadIds.contains(it.videoId) }
            .map { it.videoId }
            .toSet()
        if (autoDownloadIds.isNotEmpty()) {
            Log.i(TAG, "Cancelling ${autoDownloadIds.size} pending/running smart downloads")
            for (id in autoDownloadIds) {
                Downloads.cancel(id)
                queuedAutoDownloadIds.remove(id)
            }
            persistQueuedIds()
        }
    }

    fun isTargetSong(videoId: String): Boolean =
        videoId.isNotBlank() && lastTargetIds.contains(videoId)

    fun isAutoDownloaded(videoId: String?): Boolean {
        if (videoId.isNullOrBlank()) return false
        if (Downloads.verifiedSavedUri(videoId) == null) return false
        if (_autoDownloadedIds.value.contains(videoId)) return true
        val meta = Downloads.savedMetadata.value[videoId]
        if (meta?.isAutoDownloaded == true) {
            markAutoDownloaded(videoId)
            return true
        }
        val uri = Downloads.saved.value[videoId]
        if (uri != null) {
            val isAliasAuto = Downloads.savedMetadata.value.values.any {
                it.uri == uri && (it.isAutoDownloaded || _autoDownloadedIds.value.contains(it.videoId))
            }
            if (isAliasAuto) {
                markAutoDownloaded(videoId)
                return true
            }
        }
        return false
    }

    fun allAutoDownloadedIds(): Set<String> {
        val result = mutableSetOf<String>()
        val metaMap = Downloads.savedMetadata.value
        val savedMap = Downloads.saved.value

        for (vid in _autoDownloadedIds.value) {
            if (Downloads.verifiedSavedUri(vid) != null) {
                result.add(vid)
            }
        }

        for ((vid, meta) in metaMap) {
            if (meta.isAutoDownloaded && Downloads.verifiedSavedUri(vid) != null) {
                result.add(vid)
            }
        }

        val autoUris = HashSet<String>()
        for (vid in result) {
            savedMap[vid]?.let { autoUris.add(it) }
        }
        if (autoUris.isNotEmpty()) {
            for ((vid, uri) in savedMap) {
                if (uri in autoUris && Downloads.verifiedSavedUri(vid) != null) {
                    result.add(vid)
                }
            }
        }
        return result
    }

    fun markAutoDownloaded(videoId: String) {
        if (videoId.isBlank()) return
        val current = _autoDownloadedIds.value
        if (!current.contains(videoId)) {
            val updated = current + videoId
            _autoDownloadedIds.value = updated
            appContext?.let { ctx ->
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putStringSet(KEY_AUTO_DOWNLOADED_IDS, updated)
                    .apply()
            }
        }
    }

    internal fun exportBackupIds(): Pair<List<String>, List<String>> =
        _autoDownloadedIds.value.toList().sorted() to lastTargetIds.toList().sorted()

    internal fun markRestoredAutoIds(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val clean = ids.filter { it.isNotBlank() }
        if (clean.isEmpty()) return
        val updated = _autoDownloadedIds.value + clean
        if (updated != _autoDownloadedIds.value) {
            _autoDownloadedIds.value = updated
            appContext?.let { ctx ->
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putStringSet(KEY_AUTO_DOWNLOADED_IDS, updated)
                    .apply()
            }
        }
    }

    internal fun restoreFromBackup(
        context: Context?,
        autoIds: Collection<String>,
        targetIds: Collection<String>,
    ) {
        val cleanAuto = autoIds.filter { it.isNotBlank() }.toSet()
        val cleanTargets = targetIds.filter { it.isNotBlank() }
        lastTargetIds.clear()
        lastTargetIds.addAll(cleanTargets)
        val updatedAuto = (_autoDownloadedIds.value + cleanAuto)
        _autoDownloadedIds.value = updatedAuto
        val ctx = context ?: appContext
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putStringSet(KEY_AUTO_DOWNLOADED_IDS, updatedAuto)
            ?.putStringSet(KEY_LAST_TARGET_IDS, lastTargetIds.toSet())
            ?.apply()
    }

    fun markQueued(videoId: String) {
        if (videoId.isNotBlank() && queuedAutoDownloadIds.add(videoId)) {
            persistQueuedIds()
        }
    }

    fun onDownloadFailedOrCancelled(videoId: String) {
        if (videoId.isNotBlank() && queuedAutoDownloadIds.remove(videoId)) {
            persistQueuedIds()
        }
    }

    fun onManualDownloadRequested(videoId: String) {
        if (videoId.isNotBlank() && queuedAutoDownloadIds.remove(videoId)) {
            persistQueuedIds()
        }
    }

    private fun persistQueuedIds() {
        appContext?.let { ctx ->
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_QUEUED_IDS, queuedAutoDownloadIds.toSet())
                .apply()
        }
    }

    fun isQueuedForAutoDownload(videoId: String): Boolean =
        videoId.isNotBlank() && queuedAutoDownloadIds.contains(videoId)

    fun effectiveDownloadQualityFor(videoId: String): DownloadQuality {
        if (queuedAutoDownloadIds.contains(videoId)) {
            return when (AppSettings.autoDownloadQuality.value) {
                AutoDownloadQuality.MATCH_DOWNLOAD -> AppSettings.downloadQuality.value
                AutoDownloadQuality.LOSSLESS -> DownloadQuality.LOSSLESS
                AutoDownloadQuality.HIGH -> DownloadQuality.HIGH
                AutoDownloadQuality.STANDARD -> DownloadQuality.STANDARD
            }
        }
        return AppSettings.downloadQuality.value
    }

    fun onDownloadCompleted(ids: Iterable<String>, wasAutoDownload: Boolean = false) {
        var addedAny = false
        var removedQueued = false
        val toPersist = _autoDownloadedIds.value.toMutableSet()
        val isAnyQueued = ids.any { queuedAutoDownloadIds.contains(it) }
        val shouldMarkAuto = wasAutoDownload || isAnyQueued

        for (id in ids) {
            val wasQueued = queuedAutoDownloadIds.remove(id)
            if (wasQueued) removedQueued = true
            if (shouldMarkAuto) {
                toPersist.add(id)
                addedAny = true
            }
        }
        if (removedQueued) {
            persistQueuedIds()
        }
        if (addedAny) {
            _autoDownloadedIds.value = toPersist
            appContext?.let { ctx ->
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putStringSet(KEY_AUTO_DOWNLOADED_IDS, toPersist)
                    .apply()
            }
        }
    }

    fun onDownloadDeleted(videoId: String) {
        if (_autoDownloadedIds.value.contains(videoId)) {
            val updated = _autoDownloadedIds.value - videoId
            _autoDownloadedIds.value = updated
            appContext?.let { ctx ->
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putStringSet(KEY_AUTO_DOWNLOADED_IDS, updated)
                    .apply()
            }
        }
    }

    fun clearAutoDownloads(context: Context) {
        scope.launch {
            val ids = _autoDownloadedIds.value.toList()
            for (id in ids) {
                runCatching { Downloads.delete(context, id) }
            }
            _autoDownloadedIds.value = emptySet()
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_AUTO_DOWNLOADED_IDS, emptySet())
                .apply()
        }
    }

    fun totalAutoDownloadedBytes(context: Context): Long {
        var total = 0L
        val ids = _autoDownloadedIds.value
        for (id in ids) {
            val uriStr = Downloads.verifiedSavedUri(id) ?: continue
            total += uriSizeBytes(context, Uri.parse(uriStr))
        }
        return total
    }

    private fun uriSizeBytes(context: Context, uri: Uri): Long = runCatching {
        if (uri.scheme == "file") {
            uri.path?.let { File(it).length() } ?: 0L
        } else {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
        }
    }.getOrDefault(0L)

    fun isDeviceCharging(context: Context): Boolean = runCatching {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val batteryStatus = context.registerReceiver(null, filter)
        val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }.getOrDefault(false)

    private fun recordSyncSuccess(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SYNC, System.currentTimeMillis())
            .apply()
    }

    private suspend fun performManualSync(context: Context) = syncMutex.withLock {
        fun ensureWifiOrAbort(): Boolean {
            val g = checkWifiGuard(context)
            if (!g.allowed) {
                cancelPendingAutoDownloads()
                _runState.value = SmartDownloadRunState.AbortedNotWifi(g.reason)
                return false
            }
            return true
        }

        if (!ensureWifiOrAbort()) return@withLock

        val maxSongs = AppSettings.autoDownloadMaxSongs.value
        val maxStorageMb = AppSettings.autoDownloadMaxStorageMb.value
        val maxStorageBytes = if (maxStorageMb > 0) maxStorageMb.toLong() * 1024L * 1024L else Long.MAX_VALUE
        val target = AppSettings.autoDownloadTarget.value
        val candidates = LinkedHashMap<String, Song>()

        fun addCandidate(song: Song) {
            val id = song.videoId.trim()
            if (id.isNotBlank() && !isLocalUriOnly(id) && !candidates.containsKey(id)) {
                candidates[id] = song
            }
        }

        fun hasReachedCapacity(): Boolean = maxSongs > 0 && candidates.size >= maxSongs

        // 1. Liked songs (BOTH or LIKED_ONLY)
        if (target == AutoDownloadTarget.BOTH || target == AutoDownloadTarget.LIKED_ONLY) {
            _runState.value = SmartDownloadRunState.Collecting("高く評価した曲を取得中...")
            if (!ensureWifiOrAbort()) return@withLock
            runCatching {
                withTimeoutOrNull(25_000L) {
                    var page = YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC).getOrNull()
                        ?: YtMusicRepository.browseSongs("LM").getOrNull()
                    var pagesRead = 0
                    while (page != null && pagesRead < 50) {
                        if (!ensureWifiOrAbort()) break
                        page.songs.forEach { addCandidate(it) }
                        if (hasReachedCapacity()) break
                        val token = page.continuation ?: break
                        pagesRead++
                        page = YtMusicRepository.moreSongs(token).getOrNull()
                    }
                }
            }

            runCatching {
                OfflinePlaylists.playlists.value.firstOrNull { it.isLiked }?.songs.orEmpty()
            }.getOrNull()?.forEach { addCandidate(it) }
        }

        // 2. Frequently listened songs (BOTH or TOP_PLAYED_ONLY)
        if (!hasReachedCapacity() && (target == AutoDownloadTarget.BOTH || target == AutoDownloadTarget.TOP_PLAYED_ONLY)) {
            _runState.value = SmartDownloadRunState.Collecting("よく聴く曲を集計中...")
            runCatching {
                ListeningStats.summary(ReplayPeriod.THIS_MONTH).songs
            }.getOrNull()?.forEach { ranked -> addCandidate(ranked.song) }

            if (!hasReachedCapacity()) {
                runCatching {
                    ListeningStats.summary(ReplayPeriod.ALL_TIME).songs
                }.getOrNull()?.forEach { ranked -> addCandidate(ranked.song) }
            }
        }

        // 3. History & Playlists (if still under capacity)
        if (!hasReachedCapacity()) {
            if (!ensureWifiOrAbort()) return@withLock
            _runState.value = SmartDownloadRunState.Collecting("再生履歴・プレイリストを確認中...")
            runCatching {
                withTimeoutOrNull(10_000L) {
                    YtMusicRepository.history().getOrNull().orEmpty()
                }
            }.getOrNull()?.forEach { addCandidate(it) }
        }

        if (!hasReachedCapacity()) {
            runCatching {
                LocalPlaylistStore.playlists.value.flatMap { it.songs }
            }.getOrNull()?.forEach { addCandidate(it) }

            runCatching {
                OfflinePlaylists.playlists.value.filterNot { it.isLiked }.flatMap { it.songs }
            }.getOrNull()?.forEach { addCandidate(it) }
        }

        if (!hasReachedCapacity()) {
            if (!ensureWifiOrAbort()) return@withLock
            runCatching {
                withTimeoutOrNull(20_000L) {
                    val libShelves = YtMusicRepository.libraryPlaylists().getOrNull().orEmpty()
                    for (shelf in libShelves) {
                        if (hasReachedCapacity() || !ensureWifiOrAbort()) break
                        val bId = shelf.browseId ?: continue
                        val pSongs = YtMusicRepository.browseSongs(bId).getOrNull()?.songs.orEmpty()
                        pSongs.forEach { addCandidate(it) }
                    }
                }
            }
        }

        // 4. Fill remaining quota with YouTube Music's own Quick Picks / Radio (if target != LIKED_ONLY)
        if (!hasReachedCapacity() && target != AutoDownloadTarget.LIKED_ONLY) {
            if (!ensureWifiOrAbort()) return@withLock
            _runState.value = SmartDownloadRunState.Collecting("おすすめ曲から候補を補完中...")
            runCatching {
                withTimeoutOrNull(10_000L) {
                    YtMusicRepository.quickPicks(excludeSongIds = candidates.keys).getOrNull().orEmpty()
                }
            }.getOrNull()?.forEach { addCandidate(it) }

            if (!hasReachedCapacity()) {
                val seedTracks = candidates.values.take(8)
                for (seed in seedTracks) {
                    if (hasReachedCapacity() || !ensureWifiOrAbort()) break
                    runCatching {
                        withTimeoutOrNull(8_000L) {
                            YtMusicRepository.radio(seed.videoId).getOrNull().orEmpty()
                        }
                    }.getOrNull()?.forEach { addCandidate(it) }
                }
            }
        }

        if (!ensureWifiOrAbort()) return@withLock

        val targetList = if (maxSongs > 0) candidates.values.take(maxSongs) else candidates.values.toList()
        val targetIdSet = targetList.map { it.videoId }.toSet()
        if (targetIdSet.isNotEmpty()) {
            lastTargetIds.clear()
            lastTargetIds.addAll(targetIdSet)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_LAST_TARGET_IDS, targetIdSet)
                .apply()
        }

        // Smart rotation & pruning when over maxSongs
        val currentAutoSet = _autoDownloadedIds.value.toSet()
        val excessCount = if (maxSongs > 0) (currentAutoSet.size - maxSongs).coerceAtLeast(0) else 0
        val obsoleteCandidates = (currentAutoSet - targetIdSet).toList()
        val obsoleteIds = if (excessCount > 0) obsoleteCandidates.take(excessCount).toSet() else emptySet()
        if (targetList.isNotEmpty() && obsoleteIds.isNotEmpty()) {
            Log.i(TAG, "Pruning ${obsoleteIds.size} excess obsolete smart-downloads to fit maxSongs ($maxSongs)")
            for (oldId in obsoleteIds) {
                runCatching { Downloads.delete(context, oldId) }
            }
            val remainingValid = currentAutoSet - obsoleteIds
            _autoDownloadedIds.value = remainingValid
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_AUTO_DOWNLOADED_IDS, remainingValid)
                .apply()
        }

        var currentBytes = totalAutoDownloadedBytes(context)

        // Storage ceiling enforcement
        if (maxStorageMb > 0 && currentBytes > maxStorageBytes) {
            val reversedTargets = targetList.reversed()
            for (lowPriSong in reversedTargets) {
                if (currentBytes <= maxStorageBytes) break
                val id = lowPriSong.videoId
                if (_autoDownloadedIds.value.contains(id)) {
                    val uriStr = Downloads.verifiedSavedUri(id)
                    val sBytes = if (uriStr != null) uriSizeBytes(context, Uri.parse(uriStr)) else 0L
                    runCatching { Downloads.delete(context, id) }
                    currentBytes = (currentBytes - sBytes).coerceAtLeast(0L)
                }
            }
        }

        var alreadySaved = 0
        for (song in targetList) {
            val id = song.videoId
            if (Downloads.verifiedSavedUri(id) != null) {
                // Keep manual downloads as manual; never hijack them into AutoDownload!
                alreadySaved++
            }
        }

        val needed = targetList.filter { song ->
            Downloads.verifiedSavedUri(song.videoId) == null &&
                Downloads.active.value[song.videoId].let { it !is DownloadState.Queued && it !is DownloadState.Running }
        }

        if (needed.isEmpty()) {
            recordSyncSuccess(context)
            _runState.value = SmartDownloadRunState.Completed(queued = 0, alreadySaved = alreadySaved, skippedByLimit = 0)
            unregisterWifiDropGuard()
            return@withLock
        }

        Log.i(TAG, "Starting manual Smart Download for ${needed.size} songs on Wi-Fi (target: ${target.name})")
        val approxSongBytes = when (AppSettings.autoDownloadQuality.value) {
            AutoDownloadQuality.LOSSLESS -> 30L * 1024 * 1024
            AutoDownloadQuality.STANDARD -> 4L * 1024 * 1024
            else -> 8L * 1024 * 1024
        }
        var queuedCount = 0
        var skippedByLimit = 0

        for (song in needed) {
            if (!ensureWifiOrAbort()) return@withLock

            if (maxStorageMb > 0 && (currentBytes + approxSongBytes > maxStorageBytes)) {
                skippedByLimit = needed.size - queuedCount
                Log.i(TAG, "Storage ceiling (${maxStorageMb}MB) reached; stopping enqueue")
                break
            }

            _runState.value = SmartDownloadRunState.Downloading(
                queued = queuedCount + 1,
                total = needed.size,
                currentTitle = song.title,
            )
            markQueued(song.videoId)
            Downloads.enqueue(context, song, from = "AutoDownload")
            queuedCount++
            currentBytes += approxSongBytes
            delay(30L)
        }

        recordSyncSuccess(context)
        _runState.value = SmartDownloadRunState.Completed(
            queued = queuedCount,
            alreadySaved = alreadySaved,
            skippedByLimit = skippedByLimit,
        )
    }

    private fun isLocalUriOnly(videoId: String): Boolean =
        videoId.isBlank() || videoId.startsWith("content://") || videoId.startsWith("file://") || videoId.startsWith("/")
}

/**
 * Legacy WorkManager entry point kept solely so any already-scheduled job from an older
 * APK cleans itself up without downloading anything in the background.
 */
class AutoDownloadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        AutoDownloadManager.cancelLegacyWork(applicationContext)
        return Result.success()
    }
}
