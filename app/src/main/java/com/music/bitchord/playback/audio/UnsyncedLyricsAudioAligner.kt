package com.music.bitchord.playback.audio

import android.content.Context
import android.util.Base64
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.Http
import com.music.bitchord.data.ai.SmartMatchVerifier
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.UnsyncedLyricAnchor
import com.music.bitchord.data.lyrics.estimateUnsyncedLineIndexWithAnchors
import com.music.bitchord.data.lyrics.isLyricsSynced
import com.music.bitchord.data.lyrics.isSingableLyricLine
import com.music.bitchord.data.lyrics.matchTranscribedTextToLyricLine
import com.music.bitchord.data.lyrics.mergeUnsyncedAnchors
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.widget.MediaWidget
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Listens directly to BitChord's decoded PCM output (zero mic needed, zero extra
 * audio download) when playing a track whose lyrics have no timestamps, briefly
 * transcribes a rolling ~6-second singing clip via Gemini multimodal audio, and
 * fuzzy-matches it against the track's unsynced lyrics to lock live scroll anchors.
 *
 * Confirmed anchors are persisted per track (`unsynced_audio_anchors.json`) so
 * repeat plays start pre-anchored with zero API calls.
 */
object UnsyncedLyricsAudioAligner {

    private const val TAG = "UnsyncedAudioAlign"
    private const val TARGET_SAMPLE_RATE = 8_000
    private const val RING_SECONDS = 12
    private const val RING_CAPACITY = TARGET_SAMPLE_RATE * RING_SECONDS
    private const val CLIP_SECONDS = 5
    private const val CLIP_SAMPLES = TARGET_SAMPLE_RATE * CLIP_SECONDS
    private const val MIN_CLIP_SECONDS = 3
    private const val MIN_CLIP_SAMPLES = TARGET_SAMPLE_RATE * MIN_CLIP_SECONDS
    private const val MIN_CLIP_RMS = 0.010f
    private const val INITIAL_LISTEN_DELAY_MS = 3_400L
    private const val WARM_PANEL_LISTEN_DELAY_MS = 400L
    private const val PERIODIC_LISTEN_INTERVAL_MS = 6_000L
    private const val SEEK_LISTEN_DELAY_MS = 3_400L
    private const val RATE_LIMIT_COOLDOWN_MS = 60_000L
    private const val CACHE_FILE_NAME = "unsynced_audio_anchors.json"
    private const val MAX_CACHED_TRACKS = 400
    private const val ANCHOR_COVERAGE_RADIUS_MS = 7_500L
    /**
     * Gemini listens to a rolling 5-second clip and matches the phrase sung in
     * the final ~2–3 seconds. Compensating the vocal midpoint (~1.8s before
     * clipEndPosMs) prevents stored anchors from sitting 1–2 lines behind live
     * vocals once network latency is factored in.
     */
    private const val CLIP_ANCHOR_LEAD_COMPENSATION_MS = 1_800L

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val apiClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(16, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    @Serializable
    private data class StoredAnchor(
        val lineIndex: Int,
        val positionMs: Long,
        val confidence: Float = 0.7f,
    )

    @Serializable
    private data class AnchorDiskSnapshot(
        val tracks: Map<String, List<StoredAnchor>> = emptyMap(),
    )

    private data class ActiveTrack(
        val trackId: String,
        val title: String,
        val artist: String,
        val lines: List<LyricLine>,
        val durationMs: Long,
    )

    private val _anchors = MutableStateFlow<Map<String, List<UnsyncedLyricAnchor>>>(emptyMap())
    val anchors: StateFlow<Map<String, List<UnsyncedLyricAnchor>>> = _anchors.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cacheFile: File? = null

    @Volatile
    private var activeTrack: ActiveTrack? = null

    @Volatile
    private var playing = false

    private val visibleLyricsSurfaces = AtomicInteger(0)

    @Volatile
    private var hasWidgetsCached = false

    @Volatile
    private var lastWidgetCheckMs = 0L

    @Volatile
    private var tapEnabled = false

    private val rateLimitedUntilMs = AtomicLong(0L)
    private var listenJob: Job? = null

    // Lock-free-ish audio ring buffer guarded by tiny copy lock only during snapshot read (~0.1 ms).
    private val ringLock = Any()
    private val ringPcm = ShortArray(RING_CAPACITY)
    private var ringWritePos = 0
    private var ringFilled = 0
    private var ringLastTrackPosMs = -1L
    private var downsamplePhase = 0.0

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        val file = File(app.cacheDir, CACHE_FILE_NAME)
        cacheFile = file
        scope.launch {
            restoreCache(file)
        }
    }

    fun anchorsFor(trackId: String): List<UnsyncedLyricAnchor> =
        _anchors.value[trackId].orEmpty()

    /** Fast single volatile check called on PrecisionAudioSink's audio thread. */
    fun isAudioTapNeeded(): Boolean = tapEnabled

    /**
     * Captures decoded Float32 PCM straight from [PrecisionAudioSink], downsampling
     * to 8 kHz mono PCM16 in place with zero heap allocations on the audio thread.
     */
    fun onAudibleAudioBlock(block: AudioBlock, sampleRateHz: Int, trackPositionMs: Long) {
        if (!tapEnabled || sampleRateHz <= 0 || block.frameCount <= 0) return
        val channels = block.channelCount.coerceAtLeast(1)
        val frames = block.frameCount
        val samples = block.samples
        val step = sampleRateHz.toDouble() / TARGET_SAMPLE_RATE.toDouble()
        if (step <= 0.0) return

        synchronized(ringLock) {
            var phase = downsamplePhase
            var writePos = ringWritePos
            var filled = ringFilled
            while (phase < frames) {
                val frameIdx = phase.toInt().coerceIn(0, frames - 1)
                val base = frameIdx * channels
                var mono = 0f
                for (c in 0 until channels) {
                    mono += samples[base + c]
                }
                mono /= channels
                val pcm16 = (mono.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                ringPcm[writePos] = pcm16
                writePos = (writePos + 1) % RING_CAPACITY
                if (filled < RING_CAPACITY) filled++
                phase += step
            }
            downsamplePhase = phase - frames
            ringWritePos = writePos
            ringFilled = filled
            if (trackPositionMs >= 0L) {
                ringLastTrackPosMs = trackPositionMs
            }
        }
    }

    fun setActiveTrack(
        trackId: String?,
        title: String,
        artist: String,
        lines: List<LyricLine>?,
        durationMs: Long,
    ) {
        val cleanId = trackId?.takeIf { it.isNotBlank() }
        val usableLines = lines?.takeIf { it.isNotEmpty() && !isLyricsSynced(it) }
        val prevId = activeTrack?.trackId
        activeTrack = if (cleanId != null && usableLines != null) {
            ActiveTrack(
                trackId = cleanId,
                title = title,
                artist = artist,
                lines = usableLines,
                durationMs = durationMs,
            )
        } else {
            null
        }
        if (prevId != cleanId) {
            clearRingBuffer()
        }
        refreshRunningState(initialDelayMs = INITIAL_LISTEN_DELAY_MS)
    }

    fun onPlaybackStateChanged(isPlaying: Boolean) {
        playing = isPlaying
        refreshRunningState(initialDelayMs = INITIAL_LISTEN_DELAY_MS)
    }

    fun onPlaybackSeekOrReset() {
        clearRingBuffer()
        if (shouldRunAlignment()) {
            restartLoop(initialDelayMs = SEEK_LISTEN_DELAY_MS)
        }
    }

    fun setLyricsPanelVisible(visible: Boolean) {
        val prev = visibleLyricsSurfaces.get()
        val next = if (visible) {
            visibleLyricsSurfaces.incrementAndGet()
        } else {
            visibleLyricsSurfaces.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
        val wasVisible = prev > 0
        val nowVisible = next > 0
        if (wasVisible == nowVisible) return
        val bufferWarm = synchronized(ringLock) { ringFilled >= MIN_CLIP_SAMPLES }
        val delayMs = when {
            nowVisible && bufferWarm -> WARM_PANEL_LISTEN_DELAY_MS
            nowVisible -> 1_600L
            else -> INITIAL_LISTEN_DELAY_MS
        }
        refreshRunningState(initialDelayMs = delayMs)
    }

    internal fun visibleSurfaceCountForTest(): Int = visibleLyricsSurfaces.get()

    internal fun resetVisibleSurfacesForTest() {
        visibleLyricsSurfaces.set(0)
    }

    private fun clearRingBuffer() {
        synchronized(ringLock) {
            ringWritePos = 0
            ringFilled = 0
            ringLastTrackPosMs = -1L
            downsamplePhase = 0.0
        }
    }

    private fun effectiveGeminiKey(): String {
        val userKey = AppSettings.aiMatchApiKey.value.trim()
        if (AppSettings.aiMatchProvider.value == SmartMatchVerifier.Provider.GEMINI && userKey.isNotBlank()) {
            return userKey
        }
        return BuildConfig.GEMINI_API_KEY.trim()
    }

    /**
     * Keeps the lightweight 192 KB PCM ring buffer passively warm whenever an
     * unsynced track plays (zero network/API calls until a lyrics surface is open),
     * so opening the lyrics panel mid-song locks on within ~1–2s instead of 10s+.
     */
    private fun shouldTapAudio(): Boolean {
        if (!AppSettings.syncedLyrics.value) return false
        if (!AppSettings.unsyncedLyricsAutoScroll.value) return false
        if (!AppSettings.unsyncedLyricsAudioSync.value) return false
        if (!playing || activeTrack == null) return false
        return effectiveGeminiKey().isNotBlank()
    }

    private fun shouldRunAlignment(): Boolean {
        if (!shouldTapAudio()) return false
        return visibleLyricsSurfaces.get() > 0 || (AppSettings.widgetLyrics.value && hasPlacedWidgets())
    }

    private fun hasPlacedWidgets(): Boolean {
        val ctx = appContext ?: return false
        val now = System.currentTimeMillis()
        if (now - lastWidgetCheckMs > 15_000L) {
            lastWidgetCheckMs = now
            hasWidgetsCached = runCatching { MediaWidget.hasAnyWidgets(ctx) }.getOrDefault(false)
        }
        return hasWidgetsCached
    }

    private fun refreshRunningState(initialDelayMs: Long) {
        tapEnabled = shouldTapAudio()
        val active = shouldRunAlignment()
        if (!active) {
            listenJob?.cancel()
            listenJob = null
            return
        }
        if (listenJob?.isActive != true) {
            restartLoop(initialDelayMs)
        }
    }

    private fun restartLoop(initialDelayMs: Long) {
        listenJob?.cancel()
        listenJob = scope.launch {
            delay(initialDelayMs)
            while (isActive && shouldRunAlignment()) {
                val track = activeTrack ?: break
                runCatching {
                    attemptAlignmentStep(track)
                }.onFailure { err ->
                    Log.w(TAG, "Audio alignment step error: ${err.message}")
                }
                delay(PERIODIC_LISTEN_INTERVAL_MS)
            }
            tapEnabled = shouldTapAudio()
        }
    }

    private suspend fun attemptAlignmentStep(track: ActiveTrack) {
        if (System.currentTimeMillis() < rateLimitedUntilMs.get()) return
        val apiKey = effectiveGeminiKey()
        if (apiKey.isBlank()) return

        val clip = snapshotLatestClip() ?: return
        val (pcm16, clipEndPosMs) = clip
        if (clipEndPosMs < 0L) return

        // Skip if we already have a persisted/live anchor covering this region of the song.
        val anchorPosMs = (clipEndPosMs - CLIP_ANCHOR_LEAD_COMPENSATION_MS).coerceAtLeast(0L)
        val existing = anchorsFor(track.trackId)
        if (existing.any { abs(it.positionMs - anchorPosMs) < ANCHOR_COVERAGE_RADIUS_MS }) {
            return
        }

        // Skip silence / quiet intros so we don't waste API calls on non-vocal sections.
        if (computeRms(pcm16) < MIN_CLIP_RMS) return

        val wavBytes = encodeWavMono16(pcm16, TARGET_SAMPLE_RATE)
        val expectedIdx = estimateUnsyncedLineIndexWithAnchors(
            lines = track.lines,
            positionMs = clipEndPosMs,
            durationMs = track.durationMs,
            anchors = existing,
        )
        val prompt = buildAlignmentPrompt(track, clipEndPosMs, expectedIdx)
        val responseJson = callGeminiWithAudio(apiKey, wavBytes, prompt) ?: return

        // Verify track hasn't changed while the request was in flight.
        if (activeTrack?.trackId != track.trackId) return

        val parsed = parseJsonObject(responseJson) ?: return
        val instrumental = (parsed["instrumental"] as? JsonPrimitive)?.booleanOrNull == true
        val heard = (parsed["heard"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        val suggestedIndex = (parsed["lineIndex"] as? JsonPrimitive)?.intOrNull
            ?.takeIf { it >= 0 }
        val modelConfidence = (parsed["confidence"] as? JsonPrimitive)?.doubleOrNull?.toFloat() ?: 0.6f

        if (instrumental && heard.length < 4 && suggestedIndex == null) return

        val matched = matchTranscribedTextToLyricLine(
            lines = track.lines,
            heardText = heard,
            suggestedIndex = suggestedIndex,
            expectedLineIndex = expectedIdx,
        ) ?: return

        val combinedConfidence = ((matched.confidence * 0.65f) + (modelConfidence.coerceIn(0f, 1f) * 0.35f))
            .coerceIn(0.40f, 0.96f)
        val anchor = UnsyncedLyricAnchor(
            lineIndex = matched.lineIndex,
            positionMs = anchorPosMs,
            confidence = combinedConfidence,
        )
        val updatedList = mergeUnsyncedAnchors(anchorsFor(track.trackId), anchor)
        val updatedMap = _anchors.value.toMutableMap()
        updatedMap[track.trackId] = updatedList
        _anchors.value = updatedMap
        persistCacheAsync(updatedMap)
        Log.d(
            TAG,
            "Anchored ${track.title} @ ${anchorPosMs}ms (clipEnd=${clipEndPosMs}ms) -> line ${matched.lineIndex} (heard=\"${heard.take(24)}\", conf=$combinedConfidence)",
        )
    }

    private fun snapshotLatestClip(): Pair<ShortArray, Long>? {
        synchronized(ringLock) {
            if (ringFilled < MIN_CLIP_SAMPLES || ringLastTrackPosMs < 0L) return null
            val take = minOf(ringFilled, CLIP_SAMPLES)
            val out = ShortArray(take)
            val start = (ringWritePos - take + RING_CAPACITY) % RING_CAPACITY
            val firstPart = minOf(take, RING_CAPACITY - start)
            System.arraycopy(ringPcm, start, out, 0, firstPart)
            if (firstPart < take) {
                System.arraycopy(ringPcm, 0, out, firstPart, take - firstPart)
            }
            return out to ringLastTrackPosMs
        }
    }

    private fun computeRms(pcm: ShortArray): Float {
        if (pcm.isEmpty()) return 0f
        var sumSq = 0.0
        for (s in pcm) {
            val f = s / 32768.0
            sumSq += f * f
        }
        return sqrt(sumSq / pcm.size).toFloat()
    }

    private fun buildAlignmentPrompt(
        track: ActiveTrack,
        clipEndPosMs: Long,
        expectedIdx: Int,
    ): String {
        val singable = track.lines.indices.filter { isSingableLyricLine(track.lines[it]) }
        // Keep prompt compact for super-long songs while always covering a wide region around expectedIdx.
        val displayedIndices = if (singable.size <= 110) {
            singable
        } else {
            val centerPos = singable.indexOfFirst { it >= expectedIdx }.takeIf { it >= 0 } ?: 0
            val from = (centerPos - 45).coerceAtLeast(0)
            val to = (centerPos + 65).coerceAtMost(singable.size)
            singable.subList(from, to)
        }
        return buildString {
            appendLine("You listen to a short 5-second audio clip from a song and align it to the provided numbered lyrics.")
            appendLine("Track: ${track.title} - ${track.artist}")
            appendLine("Clip ends at: ${clipEndPosMs / 1000}s / ${(track.durationMs / 1000).coerceAtLeast(1)}s")
            appendLine("Instructions:")
            appendLine("1. Listen carefully to the singing vocals (ignore background instruments).")
            appendLine("2. If there are NO clear vocals (purely instrumental/silence), set instrumental=true, heard=\"\", lineIndex=-1.")
            appendLine("3. Otherwise, transcribe the words sung in the VERY LAST 1.5–2.5 seconds of the clip into \"heard\", and pick the numbered lineIndex that is being sung RIGHT AT THE END of the clip (prefer the later line when a phrase transitions between two lines).")
            appendLine("4. If a chorus repeats, choose the occurrence consistent with the clip timestamp.")
            appendLine("Return ONLY strict JSON: {\"instrumental\": bool, \"heard\": string, \"lineIndex\": int, \"confidence\": number}")
            appendLine()
            appendLine("Numbered lyrics:")
            for (idx in displayedIndices) {
                append(idx)
                append(": ")
                appendLine(track.lines[idx].text.trim())
            }
        }
    }

    private fun callGeminiWithAudio(apiKey: String, wavBytes: ByteArray, prompt: String): String? {
        val baseUrl = AppSettings.aiMatchBaseUrl.value
            .takeIf { AppSettings.aiMatchProvider.value == SmartMatchVerifier.Provider.GEMINI && it.isNotBlank() }
            ?.trimEnd('/')
            ?: SmartMatchVerifier.Provider.GEMINI.defaultBaseUrl
        val audioBase64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val models = listOf(
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash",
            "gemini-flash-lite-latest",
        )
        var sawRateLimit = false
        for (model in models) {
            val url = "$baseUrl/models/$model:generateContent"
            val payload = buildJsonObject {
                putJsonArray("contents") {
                    addJsonObject {
                        putJsonArray("parts") {
                            addJsonObject {
                                putJsonObject("inlineData") {
                                    put("mimeType", "audio/wav")
                                    put("data", audioBase64)
                                }
                            }
                            addJsonObject {
                                put("text", prompt)
                            }
                        }
                    }
                }
                putJsonObject("generationConfig") {
                    put("temperature", 0.0)
                    put("maxOutputTokens", 180)
                    put("responseMimeType", "application/json")
                }
            }.toString()

            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .post(payload.toRequestBody(JSON_MEDIA))
                .build()

            val (code, text) = runCatching {
                apiClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Gemini audio ($model) HTTP ${resp.code}: ${body.take(180)}")
                        return@use resp.code to null
                    }
                    val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                        ?: return@use resp.code to null
                    val candidates = root["candidates"] as? JsonArray ?: return@use resp.code to null
                    val parts = candidates.firstOrNull()?.jsonObject
                        ?.get("content")?.jsonObject
                        ?.get("parts") as? JsonArray
                        ?: return@use resp.code to null
                    val outText = parts
                        .mapNotNull { it as? JsonObject }
                        .lastOrNull { (it["thought"] as? JsonPrimitive)?.booleanOrNull != true }
                        ?.get("text")?.jsonPrimitive?.contentOrNull
                    resp.code to outText
                }
            }.getOrElse { err ->
                Log.w(TAG, "Gemini audio ($model) error: ${err.message}")
                0 to null
            }

            if (text != null) return text
            if (code == 429) {
                sawRateLimit = true
                continue
            }
            if (code == 401 || code == 403) break
        }
        if (sawRateLimit) {
            rateLimitedUntilMs.set(System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS)
        }
        return null
    }

    private fun restoreCache(file: File) {
        runCatching {
            if (!file.exists()) return
            val snapshot = json.decodeFromString<AnchorDiskSnapshot>(file.readText())
            val restored = snapshot.tracks.mapValues { (_, list) ->
                list.map { UnsyncedLyricAnchor(it.lineIndex, it.positionMs, it.confidence) }
                    .sortedBy { it.positionMs }
            }
            if (restored.isNotEmpty()) {
                _anchors.value = restored + _anchors.value
            }
        }
    }

    private fun persistCacheAsync(current: Map<String, List<UnsyncedLyricAnchor>>) {
        val file = cacheFile ?: return
        scope.launch {
            runCatching {
                val trimmed = if (current.size > MAX_CACHED_TRACKS) {
                    current.entries.toList().takeLast(MAX_CACHED_TRACKS).associate { it.key to it.value }
                } else {
                    current
                }
                val snap = AnchorDiskSnapshot(
                    tracks = trimmed.mapValues { (_, list) ->
                        list.map { StoredAnchor(it.lineIndex, it.positionMs, it.confidence) }
                    },
                )
                val tmp = File(file.parentFile, "$CACHE_FILE_NAME.tmp")
                tmp.writeText(json.encodeToString(snap))
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    private fun parseJsonObject(raw: String): JsonObject? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { json.parseToJsonElement(cleaned.substring(start, end + 1)).jsonObject }.getOrNull()
    }

    /** Encodes mono 16-bit signed PCM samples into a minimal 44-byte RIFF/WAV byte array. */
    internal fun encodeWavMono16(samples: ShortArray, sampleRate: Int): ByteArray {
        val dataSize = samples.size * 2
        val byteRate = sampleRate * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        fun writeAscii(s: String) {
            for (c in s) out.write(c.code)
        }
        fun writeLe32(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeLe16(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }

        writeAscii("RIFF")
        writeLe32(36 + dataSize)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeLe32(16) // PCM fmt chunk size
        writeLe16(1) // PCM format
        writeLe16(1) // Mono
        writeLe32(sampleRate)
        writeLe32(byteRate)
        writeLe16(2) // Block align
        writeLe16(16) // Bits per sample
        writeAscii("data")
        writeLe32(dataSize)
        for (s in samples) {
            val v = s.toInt()
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        return out.toByteArray()
    }
}
