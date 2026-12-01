package com.music.bitchord.data

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Lightweight app-wide network traffic counter backed by Android's kernel-level
 * [TrafficStats.getUidRxBytes] / [TrafficStats.getUidTxBytes].
 *
 * Measures every byte transferred by this process (OkHttp, Coil, ExoPlayer,
 * Ktor, WebView, WorkManager) with zero per-request interceptor overhead.
 */
object NetworkTrafficMeter {

    data class Snapshot(
        val bytesPerSec: Long = 0L,
        val sessionBytes: Long = 0L,
        val supported: Boolean = true,
    )

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    @Volatile
    private var baseTotalBytes: Long = -1L

    @Volatile
    private var lastTotalBytes: Long = -1L

    @Volatile
    private var lastSampleElapsedMs: Long = 0L

    /** Records the cold-start UID byte baseline so session totals start at 0 B. */
    fun init() {
        val total = readUidTotalBytes()
        if (total < 0L) {
            _snapshot.value = Snapshot(supported = false)
            return
        }
        baseTotalBytes = total
        lastTotalBytes = total
        lastSampleElapsedMs = SystemClock.elapsedRealtime()
        _snapshot.value = Snapshot(bytesPerSec = 0L, sessionBytes = 0L, supported = true)
    }

    /** Resets the session cumulative counter back to 0 B (e.g. when tapping the pill). */
    fun resetSession() {
        val total = readUidTotalBytes()
        if (total < 0L) return
        baseTotalBytes = total
        lastTotalBytes = total
        lastSampleElapsedMs = SystemClock.elapsedRealtime()
        _snapshot.value = Snapshot(bytesPerSec = 0L, sessionBytes = 0L, supported = true)
    }

    /** Samples the current UID traffic counters and updates [snapshot]. */
    fun sample(): Snapshot {
        val total = readUidTotalBytes()
        if (total < 0L) {
            val unsupported = Snapshot(supported = false)
            _snapshot.value = unsupported
            return unsupported
        }
        val now = SystemClock.elapsedRealtime()
        if (baseTotalBytes < 0L) {
            baseTotalBytes = total
            lastTotalBytes = total
            lastSampleElapsedMs = now
            val initial = Snapshot(bytesPerSec = 0L, sessionBytes = 0L, supported = true)
            _snapshot.value = initial
            return initial
        }
        val next = computeSample(
            currentTotalBytes = total,
            baseTotalBytes = baseTotalBytes,
            previousTotalBytes = lastTotalBytes,
            elapsedMs = now - lastSampleElapsedMs,
        )
        lastTotalBytes = total
        lastSampleElapsedMs = now
        _snapshot.value = next
        return next
    }

    internal fun computeSample(
        currentTotalBytes: Long,
        baseTotalBytes: Long,
        previousTotalBytes: Long,
        elapsedMs: Long,
    ): Snapshot {
        val sessionBytes = (currentTotalBytes - baseTotalBytes).coerceAtLeast(0L)
        val deltaBytes = (currentTotalBytes - previousTotalBytes).coerceAtLeast(0L)
        val bytesPerSec = if (elapsedMs > 0L) (deltaBytes * 1000L) / elapsedMs else 0L
        return Snapshot(
            bytesPerSec = bytesPerSec,
            sessionBytes = sessionBytes,
            supported = true,
        )
    }

    internal fun formatSpeed(bytesPerSec: Long): String {
        val safe = bytesPerSec.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "${safe}B/s"
            safe < 1024L * 1024L -> "${safe / 1024L}KB/s"
            else -> String.format(Locale.US, "%.1fMB/s", safe / (1024.0 * 1024.0))
        }
    }

    internal fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "${safe}B"
            safe < 1024L * 1024L -> "${safe / 1024L}KB"
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1fMB", safe / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2fGB", safe / (1024.0 * 1024.0 * 1024.0))
        }
    }

    private fun readUidTotalBytes(): Long {
        val uid = Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        if (rx == TrafficStats.UNSUPPORTED.toLong() && tx == TrafficStats.UNSUPPORTED.toLong()) {
            return -1L
        }
        return rx.coerceAtLeast(0L) + tx.coerceAtLeast(0L)
    }
}
