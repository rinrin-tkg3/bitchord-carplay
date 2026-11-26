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
 * Periodically (and on-demand) listens via the Android microphone during active playback
 * to measure Bluetooth / car-navigation acoustic output latency and automatically compensate
 * synced lyrics timing.
 *
 * - Tap into audible Float32 PCM in [PrecisionAudioSink] ONLY when enabled or measuring.
 * - Captures a brief 3.5-second 16kHz mono mic window, immediately releases `AudioRecord`,
 *   and cross-correlates 8-band mid-frequency spectral flux (300–3600 Hz) against the
 *   reference ring buffer via [AcousticLatencyEngine].
 * - Rejects noisy/quiet/speech windows using Peak-to-Sidelobe Ratio (PSR) gating.
 * - Remembers calibrated offset per Bluetooth device name and auto-resets active offset
 *   to 0 ms whenever Bluetooth disconnects.
 */
object MicLyricsLatencyCalibrator {

    private const val TAG = "MicLyricsCalibrator"
    private const val CAPTURE_DURATION_MS = 3_500L
    private const val INITIAL_DELAY_MS = 8_000L
    private const val PERIODIC_INTERVAL_MS = 45_000L
    private const val MAX_RECENT_SAMPLES = 5

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val measureLock = Mutex()
    private val referenceRing = AcousticLatencyEngine.ReferenceRingBuffer(capacityFrames = 500)

    private var appContext: Context? = null
    private var periodicJob: Job? = null

    @Volatile
    private var isLocallyPlaying = false

    @Volatile
    private var manualMeasuring = false

    @Volatile
    private var bluetoothState = BluetoothTelemetry()

    private val recentSamples = ArrayDeque<Int>(MAX_RECENT_SAMPLES)
    private var activeDeviceKey: String? = null

    private val _uiState = MutableStateFlow(MicCalibrationUi())
    val uiState: StateFlow<MicCalibrationUi> = _uiState.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
        refreshPermissionAndUi()
        scope.launch {
            AppSettings.micLyricsAutoSync.collect { enabled ->
                if (!enabled) {
                    stopPeriodicLoop()
                    AppSettings.setAutoAcousticLyricsOffsetMs(0)
                    updateUi(enabled = false, measuring = false, statusText = "オフ")
                } else {
                    restoreDeviceOffsetIfConnected()
                    updateUi(enabled = true, statusText = idleStatusText())
                    maybeStartPeriodicLoop()
                }
            }
        }
    }

    /** Fast lock-free check called on the audio thread in [PrecisionAudioSink]. */
    fun isReferenceTapNeeded(): Boolean =
        manualMeasuring || (AppSettings.micLyricsAutoSync.value && bluetoothState.isConnected && isLocallyPlaying)

    /** Called on the audible player's audio thread right after DSP processing. */
    fun onAudibleAudioBlock(block: AudioBlock, sampleRateHz: Int) {
        if (!isReferenceTapNeeded()) return
        referenceRing.pushAudioBlock(block, sampleRateHz, SystemClock.elapsedRealtimeNanos())
    }

    fun onPlaybackSeekOrReset() {
        referenceRing.reset()
    }

    fun onLocalPlaybackStateChanged(playing: Boolean) {
        if (isLocallyPlaying == playing) return
        isLocallyPlaying = playing
        if (!playing) {
            referenceRing.reset()
            stopPeriodicLoop()
        } else {
            maybeStartPeriodicLoop()
        }
        refreshPermissionAndUi()
    }

    fun onBluetoothChanged(telemetry: BluetoothTelemetry) {
        val prevConnected = bluetoothState.isConnected
        val prevName = bluetoothState.deviceName
        bluetoothState = telemetry

        if (!telemetry.isConnected) {
            activeDeviceKey = null
            recentSamples.clear()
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
            activeDeviceKey = devKey
            recentSamples.clear()
            if (AppSettings.micLyricsAutoSync.value) {
                val saved = AppSettings.savedBluetoothLyricsOffset(devKey)
                AppSettings.setAutoAcousticLyricsOffsetMs(saved)
                if (saved != 0) recentSamples.addLast(saved)
                updateUi(
                    bluetoothConnected = true,
                    deviceName = devKey,
                    autoOffsetMs = saved,
                    statusText = if (saved != 0) "記憶済みの遅延を適用中 (${formatSigned(saved)})" else "再生中に自動測定します",
                )
                maybeStartPeriodicLoop()
            } else {
                updateUi(bluetoothConnected = true, deviceName = devKey)
            }
        }
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        AppSettings.setMicLyricsAutoSync(enabled)
    }

    fun clearActiveOffset() {
        recentSamples.clear()
        AppSettings.setAutoAcousticLyricsOffsetMs(0)
        activeDeviceKey?.let { AppSettings.clearBluetoothLyricsOffset(it) }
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

    private fun restoreDeviceOffsetIfConnected() {
        if (!bluetoothState.isConnected) {
            AppSettings.setAutoAcousticLyricsOffsetMs(0)
            return
        }
        val devKey = bluetoothState.deviceName?.takeIf { it.isNotBlank() } ?: "Bluetooth Audio"
        activeDeviceKey = devKey
        val saved = AppSettings.savedBluetoothLyricsOffset(devKey)
        AppSettings.setAutoAcousticLyricsOffsetMs(saved)
        if (saved != 0 && recentSamples.isEmpty()) {
            recentSamples.addLast(saved)
        }
    }

    private fun maybeStartPeriodicLoop() {
        val ctx = appContext ?: return
        if (!AppSettings.micLyricsAutoSync.value || !isLocallyPlaying || !bluetoothState.isConnected) {
            stopPeriodicLoop()
            return
        }
        if (!hasRecordPermission(ctx)) {
            updateUi(hasPermission = false, statusText = "マイク権限が必要です")
            return
        }
        if (periodicJob?.isActive == true) return
        periodicJob = scope.launch {
            delay(INITIAL_DELAY_MS)
            while (isActive && AppSettings.micLyricsAutoSync.value && isLocallyPlaying && bluetoothState.isConnected) {
                runSingleMeasurement(ctx, manual = false)
                delay(PERIODIC_INTERVAL_MS)
            }
        }
    }

    private fun stopPeriodicLoop() {
        periodicJob?.cancel()
        periodicJob = null
    }

    @SuppressLint("MissingPermission")
    private suspend fun runSingleMeasurement(context: Context, manual: Boolean) = measureLock.withLock {
        if (!hasRecordPermission(context)) {
            updateUi(hasPermission = false, measuring = false, statusText = "マイク権限がありません")
            return@withLock
        }
        if (!isLocallyPlaying) {
            updateUi(measuring = false, statusText = "再生停止中のため待機しています")
            return@withLock
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioManager != null && audioManager.mode != AudioManager.MODE_NORMAL) {
            updateUi(measuring = false, statusText = "通話中のためスキップしました")
            return@withLock
        }

        manualMeasuring = true
        updateUi(hasPermission = true, measuring = true, statusText = "周囲の音楽をマイクで聞き取り中 (約3.5秒)...")

        try {
            // Ensure reference ring buffer has filled with at least ~2.5s of fresh audible PCM
            if (referenceRing.snapshot().size < 120) {
                delay(2_600L)
            }
            if (!isLocallyPlaying) {
                updateUi(measuring = false, statusText = "再生が停止したため中断しました")
                return@withLock
            }

            val capture = captureMicAudio()
            if (capture == null) {
                updateUi(measuring = false, statusText = "マイクの初期化に失敗しました")
                return@withLock
            }

            val (micSamples, count, endNanos) = capture
            // Verify microphone audio isn't silence
            var energy = 0.0
            for (i in 0 until count) {
                val s = micSamples[i]
                energy += s * s
            }
            val rms = sqrt(energy / count.coerceAtLeast(1))
            if (rms < 0.0025) {
                Log.d(TAG, "Mic signal too quiet (rms=$rms); skipping calibration")
                updateUi(measuring = false, statusText = "音が小さすぎるため検出できませんでした（音量を上げて再試行）")
                return@withLock
            }

            val refSnapshot = referenceRing.snapshot()
            val micFrames = AcousticLatencyEngine.extractFramesFromMono16k(micSamples, count, endNanos)
            val estimate = AcousticLatencyEngine.estimateLag(
                refFrames = refSnapshot,
                micFrames = micFrames,
                minLagMs = -100,
                maxLagMs = 3_000,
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
                return@withLock
            }

            // Round to nearest 10 ms and clamp to sane acoustic lag window [0 .. 3000 ms]
            val measuredMs = ((estimate.lagMs.coerceIn(0, 3_000) / 10.0).roundToInt() * 10)
            if (recentSamples.size >= MAX_RECENT_SAMPLES) recentSamples.removeFirst()
            recentSamples.addLast(measuredMs)

            // Robust median filter suppresses single-shot road/cabin noise outliers
            val sorted = recentSamples.sorted()
            val smoothedMs = sorted[sorted.size / 2]
            val prevApplied = AppSettings.autoAcousticLyricsOffsetMs.value
            val appliedMs = if (prevApplied > 0 && abs(smoothedMs - prevApplied) < 25) {
                prevApplied // Deadband prevents subtle micro-jitter when already locked
            } else {
                smoothedMs
            }

            AppSettings.setAutoAcousticLyricsOffsetMs(appliedMs)
            activeDeviceKey?.let { devKey ->
                AppSettings.saveBluetoothLyricsOffset(devKey, appliedMs)
            }

            Log.i(
                TAG,
                "Acoustic lag locked: raw=${estimate.lagMs}ms smoothed=${appliedMs}ms " +
                    "(corr=${"%.2f".format(estimate.peakCorrelation)} psr=${"%.1f".format(estimate.psr)} dev=$activeDeviceKey)",
            )
            updateUi(
                measuring = false,
                autoOffsetMs = appliedMs,
                lastConfidence = estimate.peakCorrelation,
                statusText = "補正ロック完了 (${formatSigned(appliedMs)} · 信頼度 ${(estimate.peakCorrelation * 100).toInt()}%)",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Mic calibration error: ${t.message}")
            updateUi(measuring = false, statusText = "測定中にエラーが発生しました")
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
        val bufferBytes = maxOf(minBuf * 2, sampleRate * 2) // >= 1s internal buffer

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

    private fun idleStatusText(): String {
        val ctx = appContext
        val enabled = AppSettings.micLyricsAutoSync.value
        val offset = AppSettings.autoAcousticLyricsOffsetMs.value
        return when {
            !enabled -> "オフ"
            ctx != null && !hasRecordPermission(ctx) -> "マイク権限の許可が必要です"
            !bluetoothState.isConnected -> "Bluetooth 接続時に自動動作します（手動測定も可）"
            offset != 0 -> "自動補正適用中 (${formatSigned(offset)}) · 定期的に微調整します"
            isLocallyPlaying -> "再生中に遅延を自動測定します"
            else -> "再生開始後に自動測定します"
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

    private fun formatSigned(ms: Int): String = if (ms >= 0) "+$ms ms" else "$ms ms"
}
