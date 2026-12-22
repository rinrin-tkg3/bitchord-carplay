package com.music.bitchord.playback.audio

import android.Manifest
import android.annotation.SuppressLint
import android.app.UiModeManager
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.audio.bluetooth.BluetoothTelemetry
import com.music.bitchord.ui.player.KnownBluetoothDeviceUi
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Adaptive real-time acoustic latency calibrator for Bluetooth / car navigation systems.
 *
 * - Remembers every connected (and paired audio) Bluetooth device with a per-device
 *   auto-sync ON/OFF toggle so users can enable calibration only for car stereos while
 *   keeping it off for low-latency earphones.
 * - Uses the intuitive lyrics timing sign: **negative** values delay lyrics (e.g. `-1.4 s`
 *   matches a 1.4 s lagging car stereo), **positive** values advance lyrics.
 * - Syncs measured lag directly into [AppSettings.lyricsOffsetMs] so the manual slider
 *   always displays the live applied offset, and lets the user manually fine-tune from
 *   that value without being overwritten on the current track.
 */
object MicLyricsLatencyCalibrator {

    private const val TAG = "MicLyricsCalibrator"
    private const val PREFS_NAME = "bitchord_mic_calibrator"
    private const val KEY_KNOWN_BT_DEVICES = "known_bt_devices_v1"
    const val ANDROID_AUTO_DEVICE_KEY = "Android Auto"

    private const val CAR_CONNECTION_URI_STRING = "content://androidx.car.app.connection"
    private const val CAR_CONNECTION_STATE = "CarConnectionState"
    private const val CAR_CONNECTION_NONE = 0

    private const val CAPTURE_DURATION_MS = 3_500L
    private const val MIN_REF_PREFILL_MS = 5_600L
    private const val TRACK_CHANGE_DELAY_MS = 6_500L
    private const val FOREGROUND_WAKE_DELAY_MS = 1_500L
    private const val FAST_RETRY_DELAY_MS = 5_000L
    private const val JUMP_CONFIRM_DELAY_MS = 3_000L
    private const val PERIODIC_INTERVAL_MS = 20_000L
    private const val MAX_FAST_RETRIES = 3
    private const val SILENCED_MIC_RMS_THRESHOLD = 0.0001

    private const val MIN_LAG_MS = -150
    private const val MAX_LAG_MS = AppSettings.MAX_AUTO_LYRICS_OFFSET_MS // 5,000 ms
    private const val MAX_RECENT_SAMPLES = 3
    private const val LARGE_JUMP_THRESHOLD_MS = 200
    private const val STRONG_CORR_THRESHOLD = 0.30f
    private const val STRONG_PSR_THRESHOLD = 4.5f
    private const val ZERO_SNAP_THRESHOLD_MS = 35

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val measureLock = Mutex()
    private val referenceRing = AcousticLatencyEngine.ReferenceRingBuffer(capacityFrames = 750)

    /** Persisted map of remembered Bluetooth device name -> whether auto-calibration is enabled. */
    private val knownDevices = ConcurrentHashMap<String, Boolean>()

    private var appContext: Context? = null
    private var periodicJob: Job? = null

    @Volatile
    private var isLocallyPlaying = false

    @Volatile
    private var manualMeasuring = false

    @Volatile
    private var manualOverrideForTrack = false

    @Volatile
    private var lastAppliedByAuto = false

    @Volatile
    private var bluetoothState = BluetoothTelemetry()

    @Volatile
    private var carConnected = false

    @Volatile
    private var carSessionDisabledByUser = false

    private val recentSamples = ArrayDeque<Int>(MAX_RECENT_SAMPLES)
    private var pendingJumpMs: Int? = null
    private var trackLocked = false

    private val _uiState = MutableStateFlow(MicCalibrationUi())
    val uiState: StateFlow<MicCalibrationUi> = _uiState.asStateFlow()

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        loadKnownDevices(app)
        discoverKnownBluetoothDevices(app)
        refreshPermissionAndUi()
        scope.launch {
            AppSettings.micLyricsAutoSync.collect { enabled ->
                if (!enabled) {
                    if (!isActiveDeviceAutoSyncAllowed()) {
                        stopPeriodicLoop()
                        clearSessionMeasurements()
                        manualOverrideForTrack = false
                        resetAutoAppliedOffsetIfNeeded()
                        updateUi(
                            enabled = false,
                            measuring = false,
                            autoOffsetMs = 0,
                            manualOverride = false,
                            statusText = idleStatusText(),
                        )
                    } else {
                        refreshPermissionAndUi()
                    }
                } else {
                    carSessionDisabledByUser = false
                    clearSessionMeasurements()
                    manualOverrideForTrack = false
                    if (isActiveDeviceAutoSyncAllowed()) {
                        resetAutoAppliedOffsetIfNeeded()
                        updateUi(
                            enabled = true,
                            autoOffsetMs = 0,
                            manualOverride = false,
                            statusText = idleStatusText(),
                        )
                        restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
                    } else {
                        updateUi(
                            enabled = true,
                            autoOffsetMs = 0,
                            manualOverride = false,
                            statusText = idleStatusText(),
                        )
                    }
                }
            }
        }
    }

    private fun isOutputConnected(): Boolean = carConnected || bluetoothState.isConnected

    private fun currentDeviceKey(): String? = when {
        carConnected -> ANDROID_AUTO_DEVICE_KEY
        bluetoothState.isConnected -> bluetoothState.deviceName?.trim()?.takeIf { it.isNotBlank() } ?: "Bluetooth Audio"
        else -> null
    }

    private fun isDeviceEnabled(deviceName: String?): Boolean {
        if (deviceName.isNullOrBlank()) return true
        return knownDevices[deviceName] ?: true
    }

    private fun isEffectiveAutoSyncEnabled(): Boolean =
        AppSettings.micLyricsAutoSync.value ||
            (carConnected && !carSessionDisabledByUser && isDeviceEnabled(ANDROID_AUTO_DEVICE_KEY))

    internal fun evaluateAutoSyncAllowed(
        masterEnabled: Boolean,
        carConnected: Boolean,
        carSessionDisabledByUser: Boolean,
        bluetoothConnected: Boolean,
        activeDeviceKey: String?,
        deviceEnabledLookup: (String?) -> Boolean,
    ): Boolean {
        if (carConnected) {
            return !carSessionDisabledByUser && deviceEnabledLookup(ANDROID_AUTO_DEVICE_KEY)
        }
        return masterEnabled && bluetoothConnected && deviceEnabledLookup(activeDeviceKey)
    }

    internal fun isActiveDeviceAutoSyncAllowed(): Boolean = evaluateAutoSyncAllowed(
        masterEnabled = AppSettings.micLyricsAutoSync.value,
        carConnected = carConnected,
        carSessionDisabledByUser = carSessionDisabledByUser,
        bluetoothConnected = bluetoothState.isConnected,
        activeDeviceKey = currentDeviceKey(),
        deviceEnabledLookup = ::isDeviceEnabled,
    )

    /** Fast lock-free check called on the audio thread in [PrecisionAudioSink]. */
    fun isReferenceTapNeeded(): Boolean =
        manualMeasuring || (isActiveDeviceAutoSyncAllowed() && isLocallyPlaying && !manualOverrideForTrack)

    /**
     * Called on the audible player's audio thread right after DSP processing.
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
     * Resets any per-track manual override and schedules a fresh measurement for the new song.
     */
    fun onTrackChanged() {
        referenceRing.reset()
        clearSessionMeasurements()
        manualOverrideForTrack = false
        if (isActiveDeviceAutoSyncAllowed() && isLocallyPlaying) {
            updateUi(
                manualOverride = false,
                statusText = "曲切替を検知 · 新しい曲の遅延を自動再計測中...",
            )
            restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
        } else {
            updateUi(manualOverride = false, statusText = idleStatusText())
        }
    }

    /** Called on user seek; flushes reference buffer and re-checks delay in case BT buffer shifted. */
    fun onPlaybackSeekOrReset() {
        referenceRing.reset()
        pendingJumpMs = null
        trackLocked = false
        if (isActiveDeviceAutoSyncAllowed() && isLocallyPlaying && !manualOverrideForTrack) {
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
            appContext?.let { syncBluetoothFromAudioManagerIfNeeded(it) }
            if (isActiveDeviceAutoSyncAllowed() && !manualOverrideForTrack) {
                restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
            }
        }
        refreshPermissionAndUi()
    }

    /**
     * Called when Android Auto / Android Automotive car projection connects or disconnects.
     * Automatically activates microphone lyrics sync during Android Auto sessions (unless the
     * user explicitly disabled Android Auto in the device list or switched it off mid-session).
     */
    fun onCarConnectionChanged(connected: Boolean) {
        if (carConnected == connected) {
            if (connected && isActiveDeviceAutoSyncAllowed() && isLocallyPlaying &&
                !manualOverrideForTrack && periodicJob?.isActive != true
            ) {
                restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
            }
            refreshPermissionAndUi()
            return
        }

        carConnected = connected
        if (connected) {
            registerKnownDevice(ANDROID_AUTO_DEVICE_KEY, defaultEnabled = true)
            carSessionDisabledByUser = false
            referenceRing.reset()
            clearSessionMeasurements()
            manualOverrideForTrack = false
            resetAutoAppliedOffsetIfNeeded()
            if (isActiveDeviceAutoSyncAllowed()) {
                updateUi(
                    enabled = true,
                    bluetoothConnected = bluetoothState.isConnected,
                    carConnected = true,
                    deviceName = ANDROID_AUTO_DEVICE_KEY,
                    autoOffsetMs = 0,
                    manualOverride = false,
                    statusText = "Android Auto 接続を検知 · 遅延を自動測定します (0〜5000ms対応)",
                )
                restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
            } else {
                stopPeriodicLoop()
                updateUi(
                    enabled = isEffectiveAutoSyncEnabled(),
                    bluetoothConnected = bluetoothState.isConnected,
                    carConnected = true,
                    deviceName = ANDROID_AUTO_DEVICE_KEY,
                    autoOffsetMs = 0,
                    manualOverride = false,
                    statusText = idleStatusText(),
                )
            }
            return
        }

        // Android Auto disconnected: clear session override and fall back cleanly to Bluetooth if connected.
        carSessionDisabledByUser = false
        referenceRing.reset()
        clearSessionMeasurements()
        manualOverrideForTrack = false
        resetAutoAppliedOffsetIfNeeded()
        if (isActiveDeviceAutoSyncAllowed()) {
            updateUi(
                enabled = isEffectiveAutoSyncEnabled(),
                bluetoothConnected = bluetoothState.isConnected,
                carConnected = false,
                deviceName = currentDeviceKey(),
                autoOffsetMs = 0,
                manualOverride = false,
                statusText = idleStatusText(),
            )
            restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
        } else {
            stopPeriodicLoop()
            updateUi(
                enabled = isEffectiveAutoSyncEnabled(),
                bluetoothConnected = bluetoothState.isConnected,
                carConnected = false,
                deviceName = currentDeviceKey(),
                autoOffsetMs = 0,
                manualOverride = false,
                statusText = idleStatusText(),
            )
        }
    }

    /**
     * Called when the Now Playing screen becomes visible in the foreground (even without opening
     * the lyrics tab). Refreshes audio-output/car state and wakes calibration immediately if not
     * yet locked (for example after Android silenced background mic capture while screen was off).
     */
    fun onPlayerScreenVisible() {
        val ctx = appContext ?: return
        syncBluetoothFromAudioManagerIfNeeded(ctx)
        scope.launch {
            val detectedCar = detectCarConnection(ctx)
            if (detectedCar && !carConnected) {
                onCarConnectionChanged(true)
            }
            refreshPermissionAndUi()
            if (!isActiveDeviceAutoSyncAllowed() || !isLocallyPlaying || manualOverrideForTrack) {
                return@launch
            }
            if (!hasRecordPermission(ctx)) return@launch
            if (!trackLocked || periodicJob?.isActive != true) {
                val minPrefillFrames = (MIN_REF_PREFILL_MS / AcousticLatencyEngine.FRAME_MS).toInt()
                val bufferWarm = referenceRing.snapshot().size >= minPrefillFrames
                val delayMs = if (bufferWarm) FOREGROUND_WAKE_DELAY_MS else TRACK_CHANGE_DELAY_MS
                restartPeriodicLoop(initialDelayMs = delayMs)
            }
        }
    }

    private fun syncBluetoothFromAudioManagerIfNeeded(context: Context) {
        if (bluetoothState.isConnected) return
        val btName = runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val outputs = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            val dev = outputs.firstOrNull { it.isSink && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                ?: outputs.firstOrNull { isBluetoothAudioOutputDevice(it) }
            dev?.let { it.productName?.toString()?.trim()?.takeIf { n -> n.isNotBlank() } ?: "Bluetooth Audio" }
        }.getOrNull()
        if (btName != null) {
            onBluetoothChanged(
                BluetoothTelemetry(
                    isConnected = true,
                    deviceName = btName,
                    codecName = "System Managed",
                    isAuthoritative = false,
                ),
            )
        }
    }

    private fun detectCarConnection(context: Context): Boolean {
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) return true
        val uiCarMode = runCatching {
            context.getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        }.getOrDefault(false)
        if (uiCarMode) return true
        return runCatching {
            val uri = Uri.parse(CAR_CONNECTION_URI_STRING) ?: return@runCatching false
            context.contentResolver.query(uri, arrayOf(CAR_CONNECTION_STATE), null, null, null)
                ?.use { it.moveToFirst() && it.getInt(0) != CAR_CONNECTION_NONE }
        }.getOrNull() == true
    }

    fun onBluetoothChanged(telemetry: BluetoothTelemetry) {
        val prevConnected = bluetoothState.isConnected
        val prevName = bluetoothState.deviceName?.trim()?.takeIf { it.isNotBlank() }
            ?: if (prevConnected) "Bluetooth Audio" else null
        bluetoothState = telemetry

        if (telemetry.isConnected) {
            val btKey = telemetry.deviceName?.trim()?.takeIf { it.isNotBlank() } ?: "Bluetooth Audio"
            registerKnownDevice(btKey, defaultEnabled = true)
        }

        // While Android Auto is active, Bluetooth A2DP frequently connects/disconnects as audio
        // hands off to car projection; never tear down the active Android Auto calibration session.
        if (carConnected) {
            refreshPermissionAndUi()
            return
        }

        if (!telemetry.isConnected) {
            referenceRing.reset()
            clearSessionMeasurements()
            manualOverrideForTrack = false
            stopPeriodicLoop()
            resetAutoAppliedOffsetIfNeeded()
            updateUi(
                enabled = isEffectiveAutoSyncEnabled(),
                bluetoothConnected = false,
                carConnected = false,
                deviceName = null,
                autoOffsetMs = 0,
                manualOverride = false,
                statusText = idleStatusText(),
            )
            return
        }

        val devKey = telemetry.deviceName?.trim()?.takeIf { it.isNotBlank() } ?: "Bluetooth Audio"

        if (!prevConnected || devKey != prevName) {
            // NEVER restore stale offset from a previous connection — car nav lag varies every session!
            referenceRing.reset()
            clearSessionMeasurements()
            manualOverrideForTrack = false
            resetAutoAppliedOffsetIfNeeded()
            if (isActiveDeviceAutoSyncAllowed()) {
                updateUi(
                    enabled = isEffectiveAutoSyncEnabled(),
                    bluetoothConnected = true,
                    carConnected = false,
                    deviceName = devKey,
                    autoOffsetMs = 0,
                    manualOverride = false,
                    statusText = "新規接続を検知 ($devKey) · 遅延を自動測定します (0〜5000ms対応)",
                )
                restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
            } else {
                stopPeriodicLoop()
                updateUi(
                    enabled = isEffectiveAutoSyncEnabled(),
                    bluetoothConnected = true,
                    carConnected = false,
                    deviceName = devKey,
                    autoOffsetMs = 0,
                    manualOverride = false,
                    statusText = idleStatusText(),
                )
            }
        } else {
            refreshPermissionAndUi()
        }
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        if (carConnected) {
            carSessionDisabledByUser = !enabled
            if (!enabled) {
                stopPeriodicLoop()
                clearSessionMeasurements()
                manualOverrideForTrack = false
                resetAutoAppliedOffsetIfNeeded()
            }
        }
        AppSettings.setMicLyricsAutoSync(enabled)
        if (carConnected && enabled && isActiveDeviceAutoSyncAllowed()) {
            clearSessionMeasurements()
            manualOverrideForTrack = false
            resetAutoAppliedOffsetIfNeeded()
            restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
        }
        refreshPermissionAndUi()
    }

    fun setDeviceAutoSyncEnabled(deviceName: String, enabled: Boolean) {
        val key = deviceName.trim()
        if (key.isBlank()) return
        knownDevices[key] = enabled
        persistKnownDevices()

        if (key == ANDROID_AUTO_DEVICE_KEY && enabled) {
            carSessionDisabledByUser = false
        }

        val isCurrent = isOutputConnected() && currentDeviceKey() == key
        if (isCurrent) {
            if (enabled && isActiveDeviceAutoSyncAllowed()) {
                manualOverrideForTrack = false
                clearSessionMeasurements()
                referenceRing.reset()
                resetAutoAppliedOffsetIfNeeded()
                updateUi(
                    enabled = isEffectiveAutoSyncEnabled(),
                    manualOverride = false,
                    autoOffsetMs = 0,
                    statusText = "$key の自動補正をオンにしました · 遅延を測定中...",
                )
                restartPeriodicLoop(initialDelayMs = TRACK_CHANGE_DELAY_MS)
            } else {
                stopPeriodicLoop()
                clearSessionMeasurements()
                manualOverrideForTrack = false
                resetAutoAppliedOffsetIfNeeded()
                updateUi(
                    enabled = isEffectiveAutoSyncEnabled(),
                    measuring = false,
                    manualOverride = false,
                    autoOffsetMs = 0,
                    statusText = idleStatusText(),
                )
            }
        } else {
            refreshPermissionAndUi()
        }
    }

    fun removeKnownDevice(deviceName: String) {
        val key = deviceName.trim()
        if (key.isBlank()) return
        if (isOutputConnected() && currentDeviceKey() == key) return
        knownDevices.remove(key)
        persistKnownDevices()
        refreshPermissionAndUi()
    }

    /**
     * Called whenever the user manually adjusts the unified slider or −/+ buttons.
     * Holds the user's manual value for the remainder of this track so background
     * monitoring does not immediately overwrite their fine-tuning.
     */
    fun onManualOffsetAdjusted(offsetMs: Int) {
        manualOverrideForTrack = true
        lastAppliedByAuto = false
        pendingJumpMs = null
        AppSettings.setAutoAcousticLyricsOffsetMs(0)
        updateUi(
            autoOffsetMs = offsetMs,
            manualOverride = true,
            statusText = if (isActiveDeviceAutoSyncAllowed()) {
                "手動調整中 (${formatSignedSec(offsetMs)}) · 次の曲または再測定で自動追従を再開"
            } else {
                idleStatusText()
            },
        )
    }

    fun clearActiveOffset() {
        clearSessionMeasurements()
        manualOverrideForTrack = false
        lastAppliedByAuto = false
        AppSettings.setAutoAcousticLyricsOffsetMs(0)
        AppSettings.setLyricsOffsetMs(0, persist = true)
        updateUi(
            autoOffsetMs = 0,
            manualOverride = false,
            statusText = "オフセットを 0.0 s にリセットしました",
        )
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
        manualOverrideForTrack = false
        scope.launch {
            runSingleMeasurement(ctx, manual = true)
        }
    }

    private fun resetAutoAppliedOffsetIfNeeded() {
        AppSettings.setAutoAcousticLyricsOffsetMs(0)
        if (lastAppliedByAuto) {
            lastAppliedByAuto = false
            AppSettings.setLyricsOffsetMs(0, persist = false)
        }
    }

    private fun applyAutoMeasuredLag(lagMs: Int) {
        // Intuitive sign: negative offset delays lyrics to match positive BT audio lag
        val signedOffsetMs = -lagMs.coerceIn(0, MAX_LAG_MS)
        lastAppliedByAuto = true
        AppSettings.setAutoAcousticLyricsOffsetMs(0)
        AppSettings.setLyricsOffsetMs(signedOffsetMs, persist = false)
    }

    private fun clearSessionMeasurements() {
        recentSamples.clear()
        pendingJumpMs = null
        trackLocked = false
    }

    private fun restartPeriodicLoop(initialDelayMs: Long) {
        stopPeriodicLoop()
        val ctx = appContext ?: return
        if (!isActiveDeviceAutoSyncAllowed() || !isLocallyPlaying || manualOverrideForTrack) {
            return
        }
        if (!hasRecordPermission(ctx)) {
            updateUi(hasPermission = false, statusText = "マイク権限が必要です")
            return
        }
        periodicJob = scope.launch {
            delay(initialDelayMs)
            var fastRetriesLeft = MAX_FAST_RETRIES
            while (isActive && isActiveDeviceAutoSyncAllowed() && isLocallyPlaying && !manualOverrideForTrack) {
                val outcome = runSingleMeasurement(ctx, manual = false)
                val nextDelay = when (outcome) {
                    MeasureOutcome.NEED_JUMP_CONFIRM -> JUMP_CONFIRM_DELAY_MS
                    MeasureOutcome.LOCKED -> {
                        fastRetriesLeft = 0
                        PERIODIC_INTERVAL_MS
                    }
                    MeasureOutcome.MIC_SILENCED -> {
                        // Android silences background mic capture when screen is off / app is
                        // backgrounded; preserve fast retries so foregrounding locks quickly.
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
        MIC_SILENCED,
        NO_LOCK,
    }

    @SuppressLint("MissingPermission")
    private suspend fun runSingleMeasurement(context: Context, manual: Boolean): MeasureOutcome = measureLock.withLock {
        if (!manual && manualOverrideForTrack) {
            return@withLock MeasureOutcome.NO_LOCK
        }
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
            if (!isLocallyPlaying || (!manual && manualOverrideForTrack)) {
                updateUi(measuring = false, statusText = idleStatusText())
                return@withLock MeasureOutcome.NO_LOCK
            }

            updateUi(hasPermission = true, measuring = true, statusText = "周囲の音楽をマイクで聞き取り中 (約3.5秒)...")
            val capture = captureMicAudio()
            if (capture == null) {
                updateUi(measuring = false, statusText = "マイクの初期化に失敗しました")
                return@withLock MeasureOutcome.NO_LOCK
            }

            if (!manual && manualOverrideForTrack) {
                updateUi(measuring = false, statusText = idleStatusText())
                return@withLock MeasureOutcome.NO_LOCK
            }

            val (micSamples, count, endNanos) = capture
            var energy = 0.0
            for (i in 0 until count) {
                val s = micSamples[i]
                energy += s * s
            }
            val rms = sqrt(energy / count.coerceAtLeast(1))
            if (rms < SILENCED_MIC_RMS_THRESHOLD) {
                Log.d(TAG, "Mic signal silent (rms=$rms; likely background mic restriction); waiting")
                updateUi(
                    measuring = false,
                    statusText = if (manual) "マイク入力が取得できませんでした（画面を表示した状態で再試行）" else idleStatusText(),
                )
                return@withLock MeasureOutcome.MIC_SILENCED
            }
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
            val measuredLagMs = if (clampedRaw < ZERO_SNAP_THRESHOLD_MS) {
                0
            } else {
                ((clampedRaw / 10.0).roundToInt() * 10).coerceIn(0, MAX_LAG_MS)
            }

            val prevAppliedLag = (-AppSettings.lyricsOffsetMs.value).coerceIn(0, MAX_LAG_MS)
            val jumpDelta = abs(measuredLagMs - prevAppliedLag)
            val isStrongLock = estimate.peakCorrelation >= STRONG_CORR_THRESHOLD && estimate.psr >= STRONG_PSR_THRESHOLD
            val isFreshTrackOrManual = manual || !trackLocked || recentSamples.isEmpty()

            if (jumpDelta >= LARGE_JUMP_THRESHOLD_MS) {
                val pending = pendingJumpMs
                val confirmedByFollowUp = pending != null && abs(measuredLagMs - pending) <= 160
                if (isFreshTrackOrManual || isStrongLock || confirmedByFollowUp) {
                    recentSamples.clear()
                    recentSamples.addLast(measuredLagMs)
                    pendingJumpMs = null
                    trackLocked = true
                    manualOverrideForTrack = false
                    applyAutoMeasuredLag(measuredLagMs)
                    val signedMs = -measuredLagMs
                    Log.i(
                        TAG,
                        "Acoustic lag jumped immediately: -${prevAppliedLag}ms -> ${signedMs}ms " +
                            "(raw=${estimate.lagMs}ms corr=${"%.2f".format(estimate.peakCorrelation)} psr=${"%.1f".format(estimate.psr)})",
                    )
                    updateUi(
                        measuring = false,
                        autoOffsetMs = signedMs,
                        manualOverride = false,
                        lastConfidence = estimate.peakCorrelation,
                        statusText = lockedStatusText(signedMs, estimate.peakCorrelation),
                    )
                    return@withLock MeasureOutcome.LOCKED
                } else {
                    pendingJumpMs = measuredLagMs
                    updateUi(
                        measuring = false,
                        lastConfidence = estimate.peakCorrelation,
                        statusText = "ラグ変化を検知 (${formatSignedMs(-measuredLagMs)}) · 確認測定中...",
                    )
                    return@withLock MeasureOutcome.NEED_JUMP_CONFIRM
                }
            }

            pendingJumpMs = null
            if (recentSamples.size >= MAX_RECENT_SAMPLES) recentSamples.removeFirst()
            recentSamples.addLast(measuredLagMs)
            val sorted = recentSamples.sorted()
            val smoothedLagMs = sorted[sorted.size / 2]
            val appliedLagMs = if (trackLocked && abs(smoothedLagMs - prevAppliedLag) < 25) {
                prevAppliedLag
            } else {
                smoothedLagMs
            }

            trackLocked = true
            manualOverrideForTrack = false
            applyAutoMeasuredLag(appliedLagMs)
            val signedMs = -appliedLagMs
            Log.i(
                TAG,
                "Acoustic lag locked: raw=${estimate.lagMs}ms applied=${signedMs}ms " +
                    "(corr=${"%.2f".format(estimate.peakCorrelation)} psr=${"%.1f".format(estimate.psr)})",
            )
            updateUi(
                measuring = false,
                autoOffsetMs = signedMs,
                manualOverride = false,
                lastConfidence = estimate.peakCorrelation,
                statusText = lockedStatusText(signedMs, estimate.peakCorrelation),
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

    private fun loadKnownDevices(context: Context) {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_KNOWN_BT_DEVICES, null)
            .orEmpty()
        if (raw.isBlank()) return
        runCatching {
            val map = json.decodeFromString<Map<String, Boolean>>(raw)
            knownDevices.clear()
            map.forEach { (name, enabled) ->
                val clean = name.trim()
                if (clean.isNotBlank()) knownDevices[clean] = enabled
            }
        }
    }

    private fun persistKnownDevices() {
        val ctx = appContext ?: return
        runCatching {
            val encoded = json.encodeToString(knownDevices.toMap())
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_KNOWN_BT_DEVICES, encoded)
                .apply()
        }
    }

    private fun registerKnownDevice(name: String, defaultEnabled: Boolean = true) {
        val clean = name.trim()
        if (clean.isBlank()) return
        if (knownDevices.putIfAbsent(clean, defaultEnabled) == null) {
            persistKnownDevices()
        }
    }

    /**
     * Seeds the remembered list with currently connected Bluetooth outputs and
     * (when permission is already granted) already-paired Bluetooth audio devices
     * so users can configure per-device ON/OFF toggles immediately.
     */
    private fun isBluetoothAudioOutputDevice(dev: AudioDeviceInfo): Boolean =
        dev.isSink && (
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_BROADCAST
                    )) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dev.type == AudioDeviceInfo.TYPE_HEARING_AID)
            )

    @SuppressLint("MissingPermission")
    fun discoverKnownBluetoothDevices(context: Context? = appContext) {
        val ctx = context ?: return
        var addedAny = false
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.forEach { dev ->
                if (isBluetoothAudioOutputDevice(dev)) {
                    val name = dev.productName?.toString()?.trim().orEmpty()
                    if (name.isNotBlank() && knownDevices.putIfAbsent(name, true) == null) {
                        addedAny = true
                    }
                }
            }
        }
        runCatching {
            val canReadBonded = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            if (canReadBonded) {
                val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                bm?.adapter?.bondedDevices?.forEach { dev ->
                    val major = dev.bluetoothClass?.majorDeviceClass
                    if (major == BluetoothClass.Device.Major.AUDIO_VIDEO) {
                        val name = dev.name?.trim().orEmpty()
                        if (name.isNotBlank() && knownDevices.putIfAbsent(name, true) == null) {
                            addedAny = true
                        }
                    }
                }
            }
        }
        if (addedAny) persistKnownDevices()
    }

    private fun buildKnownDeviceList(activeName: String?, connected: Boolean): List<KnownBluetoothDeviceUi> {
        val list = knownDevices.entries.map { (name, enabled) ->
            KnownBluetoothDeviceUi(
                name = name,
                autoSyncEnabled = enabled,
                connectedNow = connected && activeName == name,
            )
        }
        return list.sortedWith(
            compareByDescending<KnownBluetoothDeviceUi> { it.connectedNow }
                .thenBy { it.name.lowercase(Locale.ROOT) },
        )
    }

    fun hasRecordPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun refreshPermissionAndUi() {
        val ctx = appContext
        discoverKnownBluetoothDevices(ctx)
        val hasPerm = ctx != null && hasRecordPermission(ctx)
        val devName = currentDeviceKey()
        updateUi(
            enabled = isEffectiveAutoSyncEnabled(),
            bluetoothConnected = bluetoothState.isConnected,
            carConnected = carConnected,
            deviceName = devName,
            autoOffsetMs = if (lastAppliedByAuto || manualOverrideForTrack) AppSettings.lyricsOffsetMs.value else 0,
            hasPermission = hasPerm,
            manualOverride = manualOverrideForTrack,
            statusText = idleStatusText(),
        )
    }

    private fun lockedStatusText(signedOffsetMs: Int, corr: Float): String {
        val label = if (signedOffsetMs == 0) "遅延なし (0 ms)" else formatSignedMs(signedOffsetMs)
        return "自動同期中 ($label · 信頼度 ${(corr * 100).toInt()}%) · 曲ごと/20秒ごとに監視"
    }

    private fun idleStatusText(): String {
        val ctx = appContext
        val enabled = isEffectiveAutoSyncEnabled()
        val devName = currentDeviceKey()
        val liveOffset = AppSettings.lyricsOffsetMs.value
        return when {
            carConnected && carSessionDisabledByUser -> "オフ（今回のAndroid Auto接続では一時停止中）"
            carConnected && !isDeviceEnabled(ANDROID_AUTO_DEVICE_KEY) -> "Android Auto は自動補正オフに設定されています"
            !enabled -> "オフ（Android Auto 接続時は自動でON）"
            ctx != null && !hasRecordPermission(ctx) -> "マイク権限の許可が必要です"
            !isOutputConnected() -> "Bluetooth または Android Auto 接続時に自動動作します（下の機器別リストでON/OFF選択可）"
            !isDeviceEnabled(devName) -> "${devName ?: "接続中の機器"} は自動補正オフに設定されています"
            manualOverrideForTrack -> "手動調整中 (${formatSignedSec(liveOffset)}) · 次の曲または再測定で自動追従を再開"
            trackLocked && liveOffset == 0 -> "遅延なし (0 ms) · 曲切替/20秒ごとに自動再計測"
            lastAppliedByAuto && liveOffset != 0 -> "自動補正をスライダーへ同期中 (${formatSignedMs(liveOffset)})"
            isLocallyPlaying -> "再生中に 0〜5000ms の遅延を自動測定します"
            else -> "再生開始後に自動測定します（接続ごとに再計測）"
        }
    }

    private fun updateUi(
        enabled: Boolean = _uiState.value.enabled,
        measuring: Boolean = _uiState.value.measuring,
        bluetoothConnected: Boolean = _uiState.value.bluetoothConnected,
        carConnected: Boolean = _uiState.value.carConnected,
        deviceName: String? = _uiState.value.deviceName,
        autoOffsetMs: Int = _uiState.value.autoOffsetMs,
        lastConfidence: Float = _uiState.value.lastConfidence,
        statusText: String = _uiState.value.statusText,
        hasPermission: Boolean = _uiState.value.hasPermission,
        manualOverride: Boolean = _uiState.value.manualOverride,
    ) {
        val activeConnected = carConnected || bluetoothConnected
        _uiState.value = MicCalibrationUi(
            enabled = enabled,
            measuring = measuring,
            bluetoothConnected = bluetoothConnected,
            carConnected = carConnected,
            deviceName = deviceName,
            autoOffsetMs = autoOffsetMs,
            lastConfidence = lastConfidence,
            statusText = statusText,
            hasPermission = hasPermission,
            manualOverride = manualOverride,
            knownDevices = buildKnownDeviceList(deviceName, activeConnected),
        )
    }

    private fun formatSignedMs(ms: Int): String = if (ms > 0) "+$ms ms" else "$ms ms"

    private fun formatSignedSec(ms: Int): String = String.format(Locale.getDefault(), "%+.1f s", ms / 1_000f)
}
