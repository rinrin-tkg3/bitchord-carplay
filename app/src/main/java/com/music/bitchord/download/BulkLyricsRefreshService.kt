package com.music.bitchord.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.music.bitchord.MainActivity
import com.music.bitchord.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Foreground service (`dataSync`) that keeps BitChord alive with active network
 * and CPU access while [DownloadedLyricsRefresher] refreshes lyrics across
 * downloaded tracks, and reflects live progress + completion into the
 * notification shade.
 *
 * Without a foreground service, modern Android / Samsung One UI moves the app
 * to cached background state within seconds of leaving it and blocks outbound
 * sockets (`APP_BACKGROUND` / Data Saver), turning every track into a false
 * miss ("未取得").
 */
class BulkLyricsRefreshService : Service() {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var observerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastNotifyMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceAlive = true
        createChannel()
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must promote immediately before anything else to satisfy Android's FGS deadline.
        promote(DownloadedLyricsRefresher.progress.value)

        if (intent?.action == ACTION_CANCEL) {
            DownloadedLyricsRefresher.cancel()
            finishWithProgress(DownloadedLyricsRefresher.progress.value)
            return START_NOT_STICKY
        }

        val modeName = intent?.getStringExtra(EXTRA_MODE)
        val mode = modeName?.let { runCatching { DownloadedLyricsRefresher.Mode.valueOf(it) }.getOrNull() }
            ?: DownloadedLyricsRefresher.Mode.UPGRADE_TO_PRIORITY
        val runId = intent?.getLongExtra(EXTRA_RUN_ID, -1L) ?: -1L

        DownloadedLyricsRefresher.ensureRunningFromService(applicationContext, mode, runId)
        startObserving()
        return START_NOT_STICKY
    }

    private fun startObserving() {
        if (observerJob?.isActive == true) return
        observerJob = scope.launch {
            DownloadedLyricsRefresher.progress.collect { state ->
                if (state.running) {
                    val now = SystemClock.elapsedRealtime()
                    val force = state.processed == 0 ||
                        (state.total > 0 && state.processed >= state.total) ||
                        lastNotifyMs == 0L
                    if (force || now - lastNotifyMs >= NOTIFY_THROTTLE_MS) {
                        lastNotifyMs = now
                        postProgressNotification(state)
                    }
                } else {
                    finishWithProgress(state)
                }
            }
        }
    }

    private fun finishWithProgress(state: DownloadedLyricsRefresher.Progress) {
        observerJob?.cancel()
        observerJob = null
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (!state.finishedSummary.isNullOrBlank()) {
            postSummaryNotification(state)
        }
        stopSelf()
    }

    override fun onDestroy() {
        serviceAlive = false
        observerJob?.cancel()
        observerJob = null
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BitChord:BulkLyricsRefresh")
                    .apply {
                        setReferenceCounted(false)
                        acquire(MAX_LOCK_MS)
                    }
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            if (wm != null && wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "BitChord:BulkLyricsRefreshWifi")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
        }
        wifiLock = null
    }

    private fun promote(state: DownloadedLyricsRefresher.Progress) {
        val notification = buildProgressNotification(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                PROGRESS_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(PROGRESS_NOTIFICATION_ID, notification)
        }
    }

    private fun postProgressNotification(state: DownloadedLyricsRefresher.Progress) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(PROGRESS_NOTIFICATION_ID, buildProgressNotification(state)) }
    }

    private fun postSummaryNotification(state: DownloadedLyricsRefresher.Progress) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val summary = state.finishedSummary ?: return
        val wasCancelled = summary.startsWith("中止")
        val title = if (wasCancelled) "歌詞の一括再取得を中止しました" else "歌詞の一括再取得が完了しました"
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setContentIntent(openDialogPendingIntent())
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        runCatching { manager.notify(SUMMARY_NOTIFICATION_ID, notification) }
    }

    private fun buildProgressNotification(state: DownloadedLyricsRefresher.Progress): Notification {
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BulkLyricsRefreshService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val indeterminate = state.total <= 0
        val title = formatNotificationTitle(state)
        val text = formatNotificationText(state)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(state.total.coerceAtLeast(1), state.processed.coerceIn(0, state.total.coerceAtLeast(1)), indeterminate)
            .setContentIntent(openDialogPendingIntent())
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, "中止", cancelIntent)
            .build()
    }

    private fun openDialogPendingIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        2,
        Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .putExtra(EXTRA_OPEN_REFRESH_DIALOG, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "歌詞の一括再取得",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "ダウンロード済み曲の歌詞を一括再取得する際の進捗を表示します"
                setShowBadge(false)
            },
        )
    }

    companion object {
        const val CHANNEL_ID = "lyrics_refresh"
        const val PROGRESS_NOTIFICATION_ID = 0x8177
        const val SUMMARY_NOTIFICATION_ID = 0x8178
        const val ACTION_CANCEL = "com.music.bitchord.download.CANCEL_LYRICS_REFRESH"
        const val EXTRA_MODE = "mode"
        const val EXTRA_RUN_ID = "run_id"
        const val EXTRA_OPEN_REFRESH_DIALOG = "com.music.bitchord.OPEN_BULK_LYRICS_REFRESH"
        private const val NOTIFY_THROTTLE_MS = 350L
        private const val MAX_LOCK_MS = 3L * 60 * 60 * 1000L

        @Volatile
        internal var serviceAlive: Boolean = false

        private val _openRequested = MutableStateFlow(false)
        val openRequested: StateFlow<Boolean> = _openRequested.asStateFlow()

        fun consumeIntent(intent: Intent?) {
            if (intent?.getBooleanExtra(EXTRA_OPEN_REFRESH_DIALOG, false) == true) {
                intent.removeExtra(EXTRA_OPEN_REFRESH_DIALOG)
                _openRequested.value = true
            }
        }

        fun markOpenHandled() {
            _openRequested.value = false
        }

        internal fun clearSummaryNotification(context: Context) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(SUMMARY_NOTIFICATION_ID)
            }
        }

        internal fun formatNotificationTitle(state: DownloadedLyricsRefresher.Progress): String =
            if (state.total <= 0) {
                "歌詞の一括再取得を準備中..."
            } else {
                "歌詞を再取得中 (${state.processed}/${state.total}曲)"
            }

        internal fun formatNotificationText(state: DownloadedLyricsRefresher.Progress): String {
            if (state.total <= 0) {
                return state.currentTitle.ifBlank { "ダウンロード済み曲を確認しています" }
            }
            val stats = buildString {
                append("更新: ${state.updated}")
                append(" / そのまま: ${state.skipped}")
                if (state.failed > 0) append(" / 未取得: ${state.failed}")
            }
            return if (state.currentTitle.isNotBlank()) {
                "${state.currentTitle} · $stats"
            } else {
                stats
            }
        }
    }
}
