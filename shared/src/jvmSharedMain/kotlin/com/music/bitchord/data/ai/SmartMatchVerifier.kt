package com.music.bitchord.data.ai

import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.Http
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Built-in LLM semantic verifier (Google Gemini / OpenAI-compatible) for:
 * 1. Distinguishing Original vs "(〇〇MIX)" / "(〇〇ソロバージョン)" / TV Size / Short Version
 *    during Smart Download fallbacks and cross-source substitution.
 * 2. Selecting the exact matching lyrics candidate on PetitLyrics & KuGou.
 * 3. Verifying that lyrics returned by any search-based provider actually belong to the
 *    exact song & cut being played (preventing wrong-song / TV-size-on-full mismatches).
 *
 * Designed for zero-friction daily playback:
 * - Persists verified verdicts in an on-disk LRU cache (`smart_match_llm_cache.json`) so
 *   repeated plays cost 0 ms and 0 API calls.
 * - Automatic Gemini model fallback (`gemini-2.5-flash-lite` -> `gemini-2.5-flash`) and
 *   60-second cooldown on HTTP 429 rate limits so playback/lyrics never stall.
 */
object SmartMatchVerifier {

    private const val TAG = "SmartMatchVerifier"
    private const val TIMEOUT_MS = 15_000L
    private const val CACHE_SIZE = 1_000
    private const val CACHE_FILE_NAME = "smart_match_llm_cache.json"
    private const val RATE_LIMIT_COOLDOWN_MS = 60_000L
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    enum class Provider(val label: String, val defaultBaseUrl: String, val defaultModel: String) {
        GEMINI(
            label = "Google Gemini API",
            defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
            defaultModel = "gemini-flash-lite-latest",
        ),
        OPENAI_COMPATIBLE(
            label = "OpenAI / 互換API (OpenRouter・ローカルLLM等)",
            defaultBaseUrl = "https://api.openai.com/v1",
            defaultModel = "gpt-4o-mini",
        ),
    }

    data class Config(
        val enabled: Boolean = false,
        val provider: Provider = Provider.GEMINI,
        val apiKey: String = "",
        val baseUrl: String = Provider.GEMINI.defaultBaseUrl,
        val model: String = Provider.GEMINI.defaultModel,
    ) {
        val isReady: Boolean
            get() = enabled && model.isNotBlank() && (
                apiKey.isNotBlank() ||
                    (provider == Provider.OPENAI_COMPATIBLE && isLocalEndpoint(baseUrl))
                )
    }

    @Serializable
    data class TrackVerdict(
        val sameRecording: Boolean,
        val confidence: Double,
        val reason: String,
    )

    @Serializable
    data class LyricsContentVerdict(
        val matches: Boolean,
        val confidence: Double,
        val reason: String,
    )

    @Serializable
    private data class DiskCacheSnapshot(
        val tracks: Map<String, TrackVerdict> = emptyMap(),
        val lyricsPick: Map<String, Int> = emptyMap(),
        val lyricsContent: Map<String, LyricsContentVerdict> = emptyMap(),
    )

    data class LyricsCandidateInfo(
        val index: Int,
        val title: String,
        val artist: String,
        val album: String = "",
        val durationSec: Int? = null,
        val synced: Boolean = false,
        val lastLineSec: Int? = null,
        val snippet: String = "",
    )

    @Volatile
    var config: Config = Config()
        private set

    @Volatile
    private var cacheFile: File? = null

    private val rateLimitedUntilMs = AtomicLong(0L)

    private val trackCache: MutableMap<String, TrackVerdict> = Collections.synchronizedMap(
        object : LinkedHashMap<String, TrackVerdict>(CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, TrackVerdict>) = size > CACHE_SIZE
        },
    )

    private val lyricsCache: MutableMap<String, Int> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Int>(CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Int>) = size > CACHE_SIZE
        },
    )

    private val lyricsContentCache: MutableMap<String, LyricsContentVerdict> = Collections.synchronizedMap(
        object : LinkedHashMap<String, LyricsContentVerdict>(CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, LyricsContentVerdict>) = size > CACHE_SIZE
        },
    )

    private val apiClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    fun initCache(cacheDir: File) {
        val file = File(cacheDir, CACHE_FILE_NAME)
        cacheFile = file
        ioScope.launch {
            runCatching {
                if (!file.exists()) return@runCatching
                val snap = json.decodeFromString<DiskCacheSnapshot>(file.readText())
                synchronized(trackCache) { trackCache.putAll(snap.tracks) }
                synchronized(lyricsCache) { lyricsCache.putAll(snap.lyricsPick) }
                synchronized(lyricsContentCache) { lyricsContentCache.putAll(snap.lyricsContent) }
                Log.d(
                    TAG,
                    "Restored LLM cache (${snap.tracks.size} tracks, ${snap.lyricsPick.size} picks, ${snap.lyricsContent.size} lyrics)",
                )
            }
        }
    }

    private fun persistCacheAsync() {
        val file = cacheFile ?: return
        ioScope.launch {
            runCatching {
                val snap = DiskCacheSnapshot(
                    tracks = synchronized(trackCache) { LinkedHashMap(trackCache) },
                    lyricsPick = synchronized(lyricsCache) { LinkedHashMap(lyricsCache) },
                    lyricsContent = synchronized(lyricsContentCache) { LinkedHashMap(lyricsContentCache) },
                )
                val tmp = File(file.parentFile, "$CACHE_FILE_NAME.tmp")
                tmp.writeText(json.encodeToString(snap))
                tmp.renameTo(file)
            }
        }
    }

    fun updateConfig(newConfig: Config) {
        if (config != newConfig) {
            val modelOrProviderChanged = config.provider != newConfig.provider || config.model != newConfig.model
            config = newConfig
            rateLimitedUntilMs.set(0L)
            if (modelOrProviderChanged) {
                trackCache.clear()
                lyricsCache.clear()
                lyricsContentCache.clear()
            }
        }
    }

    fun isConfigured(): Boolean = config.isReady

    private fun isRateLimited(): Boolean = System.currentTimeMillis() < rateLimitedUntilMs.get()

    /**
     * Verifies whether [candidate] is the exact same recording and edition as [target].
     * Returns null when LLM verification is disabled or unavailable so caller can fall back.
     */
    suspend fun verifyTrackMatch(target: TrackMatcher.Target, candidate: Song): TrackVerdict? {
        val active = config
        if (!active.isReady || isRateLimited()) return null

        val candDur = TrackMatcher.secondsOf(candidate.durationText)
        val cacheKey = "${target.title}|${target.artist}|${target.durationSec}::${candidate.videoId}|${candidate.title}|${candidate.artist}|$candDur"
        trackCache[cacheKey]?.let { return it }

        val prompt = buildString {
            appendLine("You are a strict music recording & version matcher.")
            appendLine("Determine if Candidate is the EXACT same recording/version/cut as Target.")
            appendLine("CRITICAL RULES:")
            appendLine("1. Original vs Remix / (○○MIX) / Solo version (○○ソロバージョン) / Live / Acoustic / Arrange / Off-vocal / Instrumental / Cover are DIFFERENT recordings -> same_recording=false.")
            appendLine("2. Different character solo versions (e.g. 花陽ソロ vs 穂乃果ソロ) or different MIX names are DIFFERENT -> same_recording=false.")
            appendLine("3. Full version (~3-5 min) vs Short / TV Size / Game Size (~1-2 min) are DIFFERENT -> same_recording=false.")
            appendLine("4. If duration differs by >15 seconds (unless Target is a music video with intro/outro), same_recording=false.")
            appendLine("5. Only return true when title, edition/version, singer(s), and length clearly represent the SAME audio cut.")
            appendLine()
            appendLine("Target:")
            appendLine("  title: ${target.title}")
            appendLine("  artist: ${target.artist}")
            appendLine("  duration_sec: ${target.durationSec ?: "unknown"}")
            appendLine("  album: ${target.album.orEmpty()}")
            appendLine("Candidate:")
            appendLine("  title: ${candidate.title}")
            appendLine("  artist: ${candidate.artist}")
            appendLine("  duration_sec: ${candDur ?: "unknown"}")
            appendLine("  album: ${candidate.albumName.orEmpty()}")
            appendLine()
            appendLine("""Reply ONLY with compact JSON: {"same_recording": true|false, "confidence": 0.0-1.0, "reason": "short reason"}""")
        }

        val raw = withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) { callLlmJson(active, prompt) }
        } ?: return null

        val parsed = parseJsonObject(raw) ?: return null
        val same = (parsed["same_recording"] as? JsonPrimitive)?.booleanOrNull ?: return null
        val conf = (parsed["confidence"] as? JsonPrimitive)?.doubleOrNull ?: 0.5
        val reason = (parsed["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val verdict = TrackVerdict(sameRecording = same, confidence = conf, reason = reason)
        trackCache[cacheKey] = verdict
        persistCacheAsync()
        Log.d(TAG, "LLM track verify '${target.title}' vs '${candidate.title}' -> same=$same conf=$conf ($reason)")
        return verdict
    }

    /**
     * Asks the LLM to pick the single exact matching lyrics candidate index from [candidates],
     * or returns -1 if NONE of the candidates truly match (wrong song or wrong cut/version).
     * Returns null if LLM is disabled or unreachable.
     */
    suspend fun chooseBestLyricsCandidate(
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        candidates: List<LyricsCandidateInfo>,
    ): Int? {
        val active = config
        if (!active.isReady || candidates.isEmpty() || isRateLimited()) return null

        val targetSec = (durationMs / 1000L).toInt().takeIf { it > 0 }
        val cacheKey = buildString {
            append(title).append('|').append(artist).append('|').append(targetSec)
            candidates.forEach { append("::${it.index}:${it.title}:${it.artist}:${it.durationSec}:${it.lastLineSec}") }
        }
        lyricsCache[cacheKey]?.let { return it }

        val prompt = buildString {
            appendLine("You are a strict music lyrics matcher for Japanese & international tracks.")
            appendLine("Choose which candidate (by index) matches the EXACT song & version being played, or -1 if NONE match.")
            appendLine("CRITICAL RULES:")
            appendLine("1. Reject any candidate for a DIFFERENT song or unrelated artist.")
            appendLine("2. Reject version mismatches: Full (~4 min) vs TV Size / Short (~1.5 min), Original vs Remix/Solo/Acoustic/Live if lyrics/timing differ.")
            appendLine("3. Check duration_sec and last_line_sec against target duration_sec.")
            appendLine("4. Prefer synced=true when two candidates are equally exact.")
            appendLine()
            appendLine("Target track:")
            appendLine("  title: $title")
            appendLine("  artist: $artist")
            appendLine("  album: ${album.orEmpty()}")
            appendLine("  duration_sec: ${targetSec ?: "unknown"}")
            appendLine()
            appendLine("Candidates:")
            candidates.forEach { c ->
                appendLine(
                    "  [${c.index}] title=\"${c.title}\" artist=\"${c.artist}\" album=\"${c.album}\" " +
                        "duration_sec=${c.durationSec ?: "unknown"} synced=${c.synced} " +
                        "last_line_sec=${c.lastLineSec ?: "unknown"} snippet=\"${c.snippet.take(120).replace('\n', ' ')}\"",
                )
            }
            appendLine()
            appendLine("""Reply ONLY with compact JSON: {"best_index": <int or -1>, "reason": "short reason"}""")
        }

        val raw = withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) { callLlmJson(active, prompt) }
        } ?: return null

        val parsed = parseJsonObject(raw) ?: return null
        val chosen = (parsed["best_index"] as? JsonPrimitive)?.intOrNull ?: return null
        val valid = if (chosen == -1 || candidates.any { it.index == chosen }) chosen else -1
        lyricsCache[cacheKey] = valid
        persistCacheAsync()
        Log.d(TAG, "LLM lyrics pick '$title' -> index=$valid (${(parsed["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty()})")
        return valid
    }

    /**
     * Final cross-provider sanity check: verifies whether [lines] returned by [sourceName]
     * genuinely belong to [title] / [artist] and match its version & duration.
     * Returns null when disabled/unreachable so deterministic lyrics continue unaffected.
     */
    suspend fun verifyLyricsBelongToTrack(
        title: String,
        artist: String,
        album: String?,
        durationMs: Long,
        sourceName: String,
        lines: List<LyricLine>,
    ): LyricsContentVerdict? {
        val active = config
        if (!active.isReady || isRateLimited()) return null
        val sung = lines.filterNot { it.isGap }.filter { it.text.isNotBlank() }
        if (sung.isEmpty()) return null

        val targetSec = (durationMs / 1000L).toInt().takeIf { it > 0 }
        val timed = sung.filter { it.timeMs > 0L }
        val firstSec = timed.minOfOrNull { (it.timeMs / 1000L).toInt() }
        val lastSec = timed.maxOfOrNull { ((it.sungUntilMs ?: it.timeMs) / 1000L).toInt() }
        val headSnippet = sung.take(4).joinToString(" / ") { it.text.trim() }.take(180)
        val tailSnippet = sung.takeLast(2).joinToString(" / ") { it.text.trim() }.take(100)

        val cacheKey = "$sourceName|$title|$artist|$targetSec|$lastSec|${headSnippet.hashCode()}"
        lyricsContentCache[cacheKey]?.let { return it }

        val prompt = buildString {
            appendLine("You verify whether fetched music lyrics truly belong to the playing track.")
            appendLine("Return matches=false ONLY if the lyrics clearly belong to a DIFFERENT song, an incompatible language/artist, garbled junk, or a mismatched cut (e.g. TV-size 1.5min lyrics on a 4min full song, or off-vocal/instrumental track with wrong words).")
            appendLine("If the lyrics reasonably belong to this song (or if you are unsure), return matches=true.")
            appendLine()
            appendLine("Playing track:")
            appendLine("  title: $title")
            appendLine("  artist: $artist")
            appendLine("  album: ${album.orEmpty()}")
            appendLine("  duration_sec: ${targetSec ?: "unknown"}")
            appendLine("Fetched lyrics ($sourceName, ${sung.size} lines, synced=${timed.isNotEmpty()}, first_sec=${firstSec ?: "?"}, last_sec=${lastSec ?: "?"}):")
            appendLine("  start: $headSnippet")
            appendLine("  end: $tailSnippet")
            appendLine()
            appendLine("""Reply ONLY with compact JSON: {"matches": true|false, "confidence": 0.0-1.0, "reason": "short reason"}""")
        }

        val raw = withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) { callLlmJson(active, prompt) }
        } ?: return null

        val parsed = parseJsonObject(raw) ?: return null
        val matches = (parsed["matches"] as? JsonPrimitive)?.booleanOrNull ?: return null
        val conf = (parsed["confidence"] as? JsonPrimitive)?.doubleOrNull ?: 0.5
        val reason = (parsed["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val verdict = LyricsContentVerdict(matches = matches, confidence = conf, reason = reason)
        lyricsContentCache[cacheKey] = verdict
        persistCacheAsync()
        Log.d(TAG, "LLM lyrics content check [$sourceName] '$title' -> matches=$matches conf=$conf ($reason)")
        return verdict
    }

    suspend fun testConnection(testConfig: Config = config): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(testConfig.model.isNotBlank()) { "モデル名を入力してください" }
            require(testConfig.apiKey.isNotBlank() || isLocalEndpoint(testConfig.baseUrl)) { "APIキーを入力してください" }
            val reply = callLlmJson(
                testConfig,
                """Reply ONLY with JSON: {"ok": true, "message": "connected"}""",
            ) ?: error("LLMからの応答を取得できませんでした（APIキー・通信状況を確認してください）")
            val obj = parseJsonObject(reply) ?: error("JSON形式の応答を取得できませんでした")
            val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
            if (ok) "接続成功 (${testConfig.model})" else "応答確認: $reply"
        }
    }

    private fun callLlmJson(cfg: Config, prompt: String): String? {
        return when (cfg.provider) {
            Provider.GEMINI -> callGeminiWithFallback(cfg, prompt)
            Provider.OPENAI_COMPATIBLE -> callOpenAiCompatible(cfg, prompt)
        }
    }

    private fun callGeminiWithFallback(cfg: Config, prompt: String): String? {
        val primaryModel = cfg.model.trim().ifBlank { Provider.GEMINI.defaultModel }
        val models = buildList {
            add(primaryModel)
            if (primaryModel != "gemini-flash-lite-latest") add("gemini-flash-lite-latest")
            if (primaryModel != "gemini-3.5-flash-lite") add("gemini-3.5-flash-lite")
            if (primaryModel != "gemini-3.1-flash-lite") add("gemini-3.1-flash-lite")
        }
        var sawRateLimit = false
        for (model in models) {
            val (code, text) = callGeminiOnce(cfg, model, prompt)
            if (text != null) {
                rateLimitedUntilMs.set(0L)
                return text
            }
            if (code == 429) {
                sawRateLimit = true
                Log.w(TAG, "Gemini rate-limited (HTTP 429) on $model; trying fallback")
                continue
            }
            if (code == 401 || code == 403) {
                // Auth / invalid key error won't succeed on another model
                break
            }
        }
        if (sawRateLimit) {
            rateLimitedUntilMs.set(System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS)
            Log.w(TAG, "All Gemini models rate-limited (HTTP 429); cooling down 60s")
        }
        return null
    }

    private fun callGeminiOnce(cfg: Config, model: String, prompt: String): Pair<Int, String?> {
        val base = cfg.baseUrl.trimEnd('/').ifBlank { Provider.GEMINI.defaultBaseUrl }
        val url = "$base/models/$model:generateContent"
        val payload = buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    putJsonArray("parts") {
                        addJsonObject { put("text", prompt) }
                    }
                }
            }
            putJsonObject("generationConfig") {
                put("temperature", 0.0)
                put("maxOutputTokens", 256)
                put("responseMimeType", "application/json")
            }
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", cfg.apiKey.trim())
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()

        return runCatching {
            apiClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Gemini ($model) HTTP ${resp.code}: ${body.take(200)}")
                    return@use resp.code to null
                }
                val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                    ?: return@use resp.code to null
                val candidates = root["candidates"] as? JsonArray ?: return@use resp.code to null
                val parts = candidates.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts") as? JsonArray
                    ?: return@use resp.code to null
                val text = parts
                    .mapNotNull { it as? JsonObject }
                    .lastOrNull { (it["thought"] as? JsonPrimitive)?.booleanOrNull != true }
                    ?.get("text")?.jsonPrimitive?.contentOrNull
                resp.code to text
            }
        }.getOrElse { e ->
            Log.w(TAG, "Gemini ($model) request error: ${e.message}")
            0 to null
        }
    }

    private fun callOpenAiCompatible(cfg: Config, prompt: String): String? {
        val base = cfg.baseUrl.trimEnd('/').ifBlank { Provider.OPENAI_COMPATIBLE.defaultBaseUrl }
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        val payload = buildJsonObject {
            put("model", cfg.model.trim())
            put("temperature", 0.0)
            put("max_tokens", 180)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", "You respond strictly in valid JSON only, with no markdown fences.")
                }
                addJsonObject {
                    put("role", "user")
                    put("content", prompt)
                }
            }
        }.toString()

        val reqBuilder = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(JSON_MEDIA))
        if (cfg.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${cfg.apiKey.trim()}")
        }

        return runCatching {
            apiClient.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    if (resp.code == 429) {
                        rateLimitedUntilMs.set(System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS)
                    }
                    Log.w(TAG, "OpenAI-compat HTTP ${resp.code}: ${body.take(200)}")
                    return@use null
                }
                val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return@use null
                val choices = root["choices"] as? JsonArray ?: return@use null
                choices.firstOrNull()?.jsonObject
                    ?.get("message")?.jsonObject
                    ?.get("content")?.jsonPrimitive?.contentOrNull
            }
        }.getOrElse { e ->
            Log.w(TAG, "OpenAI-compat request error: ${e.message}")
            null
        }
    }

    internal fun parseJsonObject(raw: String): JsonObject? {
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

    private fun isLocalEndpoint(url: String): Boolean {
        val lower = url.lowercase()
        return "://localhost" in lower || "://127.0.0.1" in lower || "://192.168." in lower || "://10." in lower
    }
}
