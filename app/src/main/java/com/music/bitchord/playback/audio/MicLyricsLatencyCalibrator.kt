package com.music.bitchord.playback.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.audio.bluetooth.BluetoothTelemetry
import com.music.bitchord.ui.player.MicCalibrationUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Adaptive real-time acoustic latency calibrator for Bluetooth / car navigation systems.
 *
 * Designed specifically for real-world car head units whose Bluetooth A2DP lag:
 * - Changes on EVERY new connection (never restores stale offsets from previous drives!).
 * - Can be ~0 ms on Track 1 and suddenly jump to +2,000..+5,000 ms on Track 2 (or vice versa)
 *   after a track transition, seek, pause/resume, or mid-song Bluetooth re-buffer.
 *
 * Strategy:
 * - Supports full **0 .. 5,000 ms** lag detection using a 15-second rolling reference buffer
 *   (`capacityFrames = 750` at 50 Hz) aligned directly to ExoPlayer's playhead timeline.
 * - Immediately triggers fresh measurement ~6.5 s after every track change, seek, or resume
 *   (giving 6.5 s + 3.5 s = 10 s of reference audio to cover the full 0..5,000 ms range on
 *   the very first shot!), with fast 5 s retries if the intro was silent/noisy.
 * - Continues monitoring every 20 s mid-song:
 *   - High-confidence large lag jumps (>= 200 ms, corr >= 0.30, PSR >= 4.5) apply IMMEDIATELY
 *     so sudden car-nav desyncs are fixed in one shot without waiting minutes for a median window.
 *   - Moderate-confidence jumps confirm with a quick 3 s follow-up capture before applying.
 *   - Small steady-state jitter (< 200 ms) is smoothed with a 3-sample median + 25 ms deadband.
 * - Automatically resets to 0 ms on Bluetooth disconnect or new connection.
 */
object MicLyricsLatencyCalibrator {

    private const val TAG = "MicLyricsCalibrator"
    private const val CAPTURE_DURATION_MS = 3_500L
    private const val MIN_REF_PREFILL_MS = 5_600L
    private const val TRACK_CHANGE_DELAY_MS = 6_500L
    private const val FAST_RETRY_DELAY_MS = 5_000L
    private const val JUMP_CONFIRM_DELAY_MS = 3_000L
    private const val PERIODIC_INTERVAL_MS = 20_000L
    private const val MAX_FAST_RETRIES = 3

    private const val MIN_LAG_MS = -150
    private const val MAX_LAG_MS = AppSettings.MAX_AUTO_LYRICS_OFFSET_MS // 5,000 ms
    private const val MAX_RECENT_SAMPLES = 3
    private const val LARGE_JUMP_THRESHOLD_MS = 200
    private const val STRONG_CORR_THRESHOLD = 0.30f
    private const val STRONG_PSR_THRESHOLD = 4.5f
    private const val ZERO_SNAP_THRESHOLD_MS = 35

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val measureLock = Mutex()
    private val referenceRing = AcousticLatencyEngine.ReferenceRingBuffer(capacityFrames = 750)

    private var appContext: Context? = null
    private var periodicJob: Job? = null

    @Volatile
    private var isLocallyPlaying = false

    @Volatile
    private var manualMeasuring = false

    @Volatile
    private var bluetoothState = BluetoothTelemetry()

    private val recentSamples = ArrayDeque<Int>(MAX_RECENT_SAMPLES)
    private var pendingJumpMs: Int? = null
    private var trackLocked = false

    private val _uiState = MutableStateFlow(MicCalibrationUi())
    val uiState: StateFlow<MicCalibrationUi> = _uiState.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
        refreshPermissionAndUi()
        scope.launch {
            AppSettings.micLyricsAutoSync.collect { enabled ->
                if (!enabled) {
                    stopPeriodicLoop()
                    clearSessionMeasurements()
                    AppSettings.setAutoAcousticLyricsOffsetMs(0)
                    updateUi(enabled = false, measuring = false, autoOffsetMs = 0, statusText = "オフ")
                } else {
                    clearSessionMeasurements()
                    AppSettings.setAutoAcousticLyricsOffsetMs(0)
                    updateUi(enabled = true, autoOffsetMs = 0, statusText = idleStatusText())
                    restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
                }
            }
        }
    }

    /** Fast lock-free check called on the audio thread in [PrecisionAudioSink]. */
    fun isReferenceTapNeeded(): Boolean =
        manualMeasuring || (AppSettings.micLyricsAutoSync.value && bluetoothState.isConnected && isLocallyPlaying)

    /**
     * Called on the audible player's audio thread right after DSP processing.
     * [playheadBlockEndNanos] is the wall-clock `elapsedRealtimeNanos` instant when ExoPlayer's
     * playhead (the lyrics clock) reaches the end of [block], eliminating AudioTrack buffer bias.
     */
    fun onAudibleAudioBlock(
        block: AudioBlock,
        sampleRateHz: Int,
        playheadBlockEndNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ) {
        if (!isReferenceTapNeeded()) return
        referenceRing.pushAudioBlock(block, sampleRateHz, playheadBlockEndNanos)
    }

    /**
     * Called on every track transition (normal advance, skip, or crossfade handoff).
     * Car navigation systems frequently shift Bluetooth A2DP latency dramatically between songs
     * (e.g. 0 ms on Track 1 -> 2,500+ ms on Track 2), so we flush the previous song's samples
     * and schedule an immediate fresh measurement for the new song.
     */
    fun onTrackChanged() {
        referenceRing.reset()
        clearSessionMeasurements()
        if (AppSettings.micLyricsAutoSync.value && bluetoothState.isConnected && isLocallyPlaying) {
            updateUi(statusText = "曲切替を検知 · 新しい曲の遅延を自動再計測中...")
            restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
        }
    }

    /** Called on user seek; flushes reference buffer and re-checks delay in case BT buffer shifted. */
    fun onPlaybackSeekOrReset() {
        referenceRing.reset()
        pendingJumpMs = null
        trackLocked = false
        if (AppSettings.micLyricsAutoSync.value && bluetoothState.isConnected && isLocallyPlaying) {
            restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
        }
    }

    fun onLocalPlaybackStateChanged(playing: Boolean) {
        if (isLocallyPlaying == playing) return
        isLocallyPlaying = playing
        referenceRing.reset()
        clearSessionMeasurements()
        if (!playing) {
            stopPeriodicLoop()
        } else {
            restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
        }
        refreshPermissionAndUi()
    }

    fun onBluetoothChanged(telemetry: BluetoothTelemetry) {
        val prevConnected = bluetoothState.isConnected
        val prevName = bluetoothState.deviceName
        bluetoothState = telemetry

        if (!telemetry.isConnected) {
            referenceRing.reset()
            clearSessionMeasurements()
            stopPeriodicLoop()
            AppSettings.setAutoAcousticLyricsOffsetMs(0)
            updateUi(
                bluetoothConnected = false,
                deviceName = null,
                autoOffsetMs = 0,
                statusText = if (AppSettings.micLyricsAutoSync.value) "Bluetooth 接続待機中" else "オフ",
            )
            return
        }

        val devKey = telemetry.deviceName?.takeIf { it.isNotBlank() } ?: "Bluetooth Audio"
        if (!prevConnected || devKey != prevName) {
            // NEVER restore stale offset from a previous connection — car nav lag varies every session!
            referenceRing.reset()
            clearSessionMeasurements()
            AppSettings.setAutoAcousticLyricsOffsetMs(0)
            if (AppSettings.micLyricsAutoSync.value) {
                updateUi(
                    bluetoothConnected = true,
                    deviceName = devKey,
                    autoOffsetMs = 0,
                    statusText = "新規接続を検知 · 今回の遅延を自動測定します (0〜5000ms対応)",
                )
                restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
            } else {
                updateUi(bluetoothConnected = true, deviceName = devKey, autoOffsetMs = 0)
            }
        }
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        AppSettings.setMicLyricsAutoSync(enabled)
    }

    fun clearActiveOffset() {
        clearSessionMeasurements()
        AppSettings.setAutoAcousticLyricsOffsetMs(0)
        updateUi(autoOffsetMs = 0, statusText = "自動補正を 0 ms にリセットしました")
    }

    fun triggerImmediateCalibration() {
        val ctx = appContext ?: return
        if (!hasRecordPermission(ctx)) {
            updateUi(hasPermission = false, statusText = "マイク権限を許可してください")
            return
        }
        if (!isLocallyPlaying) {
            updateUi(statusText = "音楽を再生してから測定してください")
            return
        }
        scope.launch {
            runSingleMeasurement(ctx, manual = true)
        }
    }

    private fun clearSessionMeasurements() {
        recentSamples.clear()
        pendingJumpMs = null
        trackLocked = false
    }

    private fun restartPeriodicLoop(initialDelayMs: Long) {
        stopPeriodicLoop()
        val ctx = appContext ?: return
        if (!AppSettings.micLyricsAutoSync.value || !isLocallyPlaying || !bluetoothState.isConnected) {
            return
        }
        if (!hasRecordPermission(ctx)) {
            updateUi(hasPermission = false, statusText = "マイク権限が必要です")
            return
        }
        periodicJob = scope.launch {
            delay(initialDelayMs)
            var fastRetriesLeft = MAX_FAST_RETRIES
            while (isActive && AppSettings.micLyricsAutoSync.value && isLocallyPlaying && bluetoothState.isConnected) {
                val outcome = runSingleMeasurement(ctx, manual = false)
                val nextDelay = when (outcome) {
                    MeasureOutcome.NEED_JUMP_CONFIRM -> JUMP_CONFIRM_DELAY_MS
                    MeasureOutcome.LOCKED -> {
                        fastRetriesLeft = 0
                        PERIODIC_INTERVAL_MS
                    }
                    MeasureOutcome.NO_LOCK -> {
                        if (!trackLocked && fastRetriesLeft > 0) {
                            fastRetriesLeft--
                            FAST_RETRY_DELAY_MS
                        } else {
                            PERIODIC_INTERVAL_MS
                        }
                    }
                }
                delay(nextDelay)
            }
        }
    }

    private fun stopPeriodicLoop() {
        periodicJob?.cancel()
        periodicJob = null
    }

    private enum class MeasureOutcome {
        LOCKED,
        NEED_JUMP_CONFIRM,
        NO_LOCK,
    }

    @SuppressLint("MissingPermission")
    private suspend fun runSingleMeasurement(context: Context, manual: Boolean): MeasureOutcome = measureLock.withLock {
        if (!hasRecordPermission(context)) {
            updateUi(hasPermission = false, measuring = false, statusText = "マイク権限がありません")
            return@withLock MeasureOutcome.NO_LOCK
        }
        if (!isLocallyPlaying) {
            updateUi(measuring = false, statusText = "再生停止中のため待機しています")
            return@withLock MeasureOutcome.NO_LOCK
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioManager != null && audioManager.mode != AudioManager.MODE_NORMAL) {
            updateUi(measuring = false, statusText = "通話中のためスキップしました")
            return@withLock MeasureOutcome.NO_LOCK
        }

        manualMeasuring = true
        try {
            // Ensure reference ring buffer has enough history (>= 5.6s -> 280 frames) so that
            // after 3.5s mic capture (~9.1s total), lags all the way up to 5,000 ms have full overlap!
            val minPrefillFrames = (MIN_REF_PREFILL_MS / AcousticLatencyEngine.FRAME_MS).toInt()
            val curFrames = referenceRing.snapshot().size
            if (curFrames < minPrefillFrames) {
                val neededMs = ((minPrefillFrames - curFrames) * AcousticLatencyEngine.FRAME_MS.toLong())
                    .coerceIn(500L, MIN_REF_PREFILL_MS)
                updateUi(
                    hasPermission = true,
                    measuring = true,
                    statusText = "最大5000ms遅延を検出するため基準音声を収集中 (${(neededMs / 1000.0).roundToInt().coerceAtLeast(1)}秒)...",
                )
                delay(neededMs)
            }
            if (!isLocallyPlaying) {
                updateUi(measuring = false, statusText = "再生が停止したため中断しました")
                return@withLock MeasureOutcome.NO_LOCK
            }

            updateUi(hasPermission = true, measuring = true, statusText = "周囲の音楽をマイクで聞き取り中 (約3.5秒)...")
            val capture = captureMicAudio()
            if (capture == null) {
                updateUi(measuring = false, statusText = "マイクの初期化に失敗しました")
                return@withLock MeasureOutcome.NO_LOCK
            }

            val (micSamples, count, endNanos) = capture
            var energy = 0.0
            for (i in 0 until count) {
                val s = micSamples[i]
                energy += s * s
            }
            val rms = sqrt(energy / count.coerceAtLeast(1))
            if (rms < 0.0025) {
                Log.d(TAG, "Mic signal too quiet (rms=$rms); skipping calibration")
                updateUi(
                    measuring = false,
                    statusText = if (manual) "音が小さすぎるため検出できませんでした（音量を上げて再試行）" else idleStatusText(),
                )
                return@withLock MeasureOutcome.NO_LOCK
            }

            val refSnapshot = referenceRing.snapshot()
            val micFrames = AcousticLatencyEngine.extractFramesFromMono16k(micSamples, count, endNanos)
            val estimate = AcousticLatencyEngine.estimateLag(
                refFrames = refSnapshot,
                micFrames = micFrames,
                minLagMs = MIN_LAG_MS,
                maxLagMs = MAX_LAG_MS,
            )

            if (estimate == null || !estimate.confident) {
                val detail = if (estimate != null) {
                    "雑音等のため確信度不足 (相関=${"%.2f".format(estimate.peakCorrelation)}, PSR=${"%.1f".format(estimate.psr)})"
                } else {
                    "基準音声の照合に失敗しました"
                }
                Log.d(TAG, "Calibration discarded: $detail")
                updateUi(
                    measuring = false,
                    lastConfidence = estimate?.peakCorrelation ?: 0f,
                    statusText = if (manual) "$detail — 前回の補正を維持" else idleStatusText(),
                )
                return@withLock MeasureOutcome.NO_LOCK
            }

            // Round to nearest 10 ms, clamp to [0 .. 5000 ms], and snap tiny <35 ms readings to clean 0 ms
            val clampedRaw = estimate.lagMs.coerceIn(0, MAX_LAG_MS)
            val measuredMs = if (clampedRaw < ZERO_SNAP_THRESHOLD_MS) {
                0
            } else {
                ((clampedRaw / 10.0).roundToInt() * 10).coerceIn(0, MAX_LAG_MS)
            }

            val prevApplied = AppSettings.autoAcousticLyricsOffsetMs.value
            val jumpDelta = abs(measuredMs - prevApplied)
            val isStrongLock = estimate.peakCorrelation >= STRONG_CORR_THRESHOLD && estimate.psr >= STRONG_PSR_THRESHOLD
            val isFreshTrackOrManual = manual || !trackLocked || recentSamples.isEmpty()

            // Handle sudden large lag changes between tracks or mid-song (e.g. 0 ms -> 3500 ms or 3500 ms -> 0 ms)
            if (jumpDelta >= LARGE_JUMP_THRESHOLD_MS) {
                val pending = pendingJumpMs
                val confirmedByFollowUp = pending != null && abs(measuredMs - pending) <= 160
                if (isFreshTrackOrManual || isStrongLock || confirmedByFollowUp) {
                    // Apply immediately without waiting for old samples to drain out of a median buffer!
                    recentSamples.clear()
                    recentSamples.addLast(measuredMs)
                    pendingJumpMs = null
                    trackLocked = true
                    AppSettings.setAutoAcousticLyricsOffsetMs(measuredMs)
                    Log.i(
                        TAG,
                        "Acoustic lag jumped immediately: $prevApplied ms -> $measuredMs ms " +
                            "(raw=${estimate.lagMs}ms corr=${"%.2f".format(estimate.peakCorrelation)} psr=${"%.1f".format(estimate.psr)})",
                    )
                    updateUi(
                        measuring = false,
                        autoOffsetMs = measuredMs,
                        lastConfidence = estimate.peakCorrelation,
                        statusText = lockedStatusText(measuredMs, estimate.peakCorrelation),
                    )
                    return@withLock MeasureOutcome.LOCKED
                } else {
                    // Moderate-confidence mid-song jump: confirm in 3 seconds so road noise never causes false jumps
                    pendingJumpMs = measuredMs
                    Log.d(
                        TAG,
                        "Moderate jump candidate $prevApplied ms -> $measuredMs ms " +
                            "(corr=${"%.2f".format(estimate.peakCorrelation)} psr=${"%.1f".format(estimate.psr)}); confirming in 3s",
                    )
                    updateUi(
                        measuring = false,
                        lastConfidence = estimate.peakCorrelation,
                        statusText = "ラグ変化を検知 (${formatSigned(measuredMs)}) · 確認測定中...",
                    )
                    return@withLock MeasureOutcome.NEED_JUMP_CONFIRM
                }
            }

            // Small steady-state refinement (< 200 ms): use tight 3-sample median + 25 ms deadband
            pendingJumpMs = null
            if (recentSamples.size >= MAX_RECENT_SAMPLES) recentSamples.removeFirst()
            recentSamples.addLast(measuredMs)
            val sorted = recentSamples.sorted()
            val smoothedMs = sorted[sorted.size / 2]
            val appliedMs = if (trackLocked && abs(smoothedMs - prevApplied) < 25) {
                prevApplied
            } else {
                smoothedMs
            }

            trackLocked = true
            AppSettings.setAutoAcousticLyricsOffsetMs(appliedMs)
            Log.i(
                TAG,
                "Acoustic lag locked: raw=${estimate.lagMs}ms applied=${appliedMs}ms " +
                    "(corr=${"%.2f".format(estimate.peakCorrelation)} psr=${"%.1f".format(estimate.psr)})",
            )
            updateUi(
                measuring = false,
                autoOffsetMs = appliedMs,
                lastConfidence = estimate.peakCorrelation,
                statusText = lockedStatusText(appliedMs, estimate.peakCorrelation),
            )
            return@withLock MeasureOutcome.LOCKED
        } catch (t: Throwable) {
            Log.w(TAG, "Mic calibration error: ${t.message}")
            updateUi(measuring = false, statusText = "測定中にエラーが発生しました")
            return@withLock MeasureOutcome.NO_LOCK
        } finally {
            manualMeasuring = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun captureMicAudio(): Triple<FloatArray, Int, Long>? {
        val sampleRate = AcousticLatencyEngine.SAMPLE_RATE_HZ
        val targetSamples = ((sampleRate * CAPTURE_DURATION_MS) / 1000L).toInt()
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val bufferBytes = maxOf(minBuf * 2, sampleRate * 2)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.MIC,
        )
        var recorder: AudioRecord? = null
        for (src in sources) {
            val candidate = runCatching {
                AudioRecord(
                    src,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes,
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                recorder = candidate
                break
            } else {
                runCatching { candidate?.release() }
            }
        }
        val rec = recorder ?: return null

        val outFloat = FloatArray(targetSamples)
        val shortChunk = ShortArray(1024)
        var written = 0
        var endNanos = 0L

        try {
            rec.startRecording()
            while (written < targetSamples && isLocallyPlaying) {
                val toRead = minOf(shortChunk.size, targetSamples - written)
                val read = rec.read(shortChunk, 0, toRead)
                if (read > 0) {
                    endNanos = SystemClock.elapsedRealtimeNanos()
                    for (i in 0 until read) {
                        outFloat[written + i] = shortChunk[i] / 32768f
                    }
                    written += read
                } else if (read < 0) {
                    break
                }
            }
        } finally {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        return if (written >= sampleRate * 2) Triple(outFloat, written, endNanos) else null
    }

    fun hasRecordPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun refreshPermissionAndUi() {
        val ctx = appContext
        val hasPerm = ctx != null && hasRecordPermission(ctx)
        updateUi(
            enabled = AppSettings.micLyricsAutoSync.value,
            bluetoothConnected = bluetoothState.isConnected,
            deviceName = bluetoothState.deviceName,
            autoOffsetMs = AppSettings.autoAcousticLyricsOffsetMs.value,
            hasPermission = hasPerm,
            statusText = idleStatusText(),
        )
    }

    private fun lockedStatusText(offsetMs: Int, corr: Float): String {
        val label = if (offsetMs == 0) "遅延なし (0 ms)" else formatSigned(offsetMs)
        return "自動追従中 ($label · 信頼度 ${(corr * 100).toInt()}%) · 曲ごと/20秒ごとに監視"
    }

    private fun idleStatusText(): String {
        val ctx = appContext
        val enabled = AppSettings.micLyricsAutoSync.value
        val offset = AppSettings.autoAcousticLyricsOffsetMs.value
        return when {
            !enabled -> "オフ"
            ctx != null && !hasRecordPermission(ctx) -> "マイク権限の許可が必要です"
            !bluetoothState.isConnected -> "Bluetooth 接続時に自動動作します（手動測定も可 · 0〜5000ms）"
            trackLocked && offset == 0 -> "遅延なし (0 ms) · 曲切替/20秒ごとに自動再計測"
            offset != 0 -> "自動補正適用中 (${formatSigned(offset)}) · 曲切替/20秒ごとに自動追従"
            isLocallyPlaying -> "再生中に 0〜5000ms の遅延を自動測定します"
            else -> "再生開始後に自動測定します（接続ごとに再計測）"
        }
    }

    private fun updateUi(
        enabled: Boolean = _uiState.value.enabled,
        measuring: Boolean = _uiState.value.measuring,
        bluetoothConnected: Boolean = _uiState.value.bluetoothConnected,
        deviceName: String? = _uiState.value.deviceName,
        autoOffsetMs: Int = _uiState.value.autoOffsetMs,
        lastConfidence: Float = _uiState.value.lastConfidence,
        statusText: String = _uiState.value.statusText,
        hasPermission: Boolean = _uiState.value.hasPermission,
    ) {
        _uiState.value = MicCalibrationUi(
            enabled = enabled,
            measuring = measuring,
            bluetoothConnected = bluetoothConnected,
            deviceName = deviceName,
            autoOffsetMs = autoOffsetMs,
            lastConfidence = lastConfidence,
            statusText = statusText,
            hasPermission = hasPermission,
        )
    }

    private fun formatSigned(ms: Int): String = if (ms > 0) "+$ms ms" else "$ms ms"
}
