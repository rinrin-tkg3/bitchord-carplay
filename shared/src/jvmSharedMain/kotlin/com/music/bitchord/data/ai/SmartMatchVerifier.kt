package com.music.bitchord.data.ai

import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.Http
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * Optional LLM-backed semantic verifier for ambiguous track download fallbacks
 * and lyrics candidate matching (e.g. distinguishing Original vs "(〇〇MIX)" /
 * "(〇〇ソロバージョン)" / TV Size / Short Version / wrong song).
 *
 * Designed to fail fast and safely: deterministic rules always run first, and
 * any timeout/network/config error cleanly falls back to deterministic logic.
 */
object SmartMatchVerifier {

    private const val TAG = "SmartMatchVerifier"
    private const val TIMEOUT_MS = 8_000L
    private const val CACHE_SIZE = 256
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    enum class Provider(val label: String, val defaultBaseUrl: String, val defaultModel: String) {
        GEMINI(
            label = "Google Gemini API",
            defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
            defaultModel = "gemini-2.5-flash",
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

    data class TrackVerdict(
        val sameRecording: Boolean,
        val confidence: Double,
        val reason: String,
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

    private val apiClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(9, TimeUnit.SECONDS)
            .build()
    }

    fun updateConfig(newConfig: Config) {
        if (config != newConfig) {
            config = newConfig
            trackCache.clear()
            lyricsCache.clear()
        }
    }

    fun isConfigured(): Boolean = config.isReady

    /**
     * Verifies whether [candidate] is the exact same recording and edition as [target].
     * Returns null when LLM verification is disabled or unavailable so caller can fall back.
     */
    suspend fun verifyTrackMatch(target: TrackMatcher.Target, candidate: Song): TrackVerdict? {
        val active = config
        if (!active.isReady) return null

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
        if (!active.isReady || candidates.isEmpty()) return null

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
        Log.d(TAG, "LLM lyrics pick '$title' -> index=$valid (${(parsed["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty()})")
        return valid
    }

    suspend fun testConnection(testConfig: Config = config): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(testConfig.model.isNotBlank()) { "モデル名を入力してください" }
            require(testConfig.apiKey.isNotBlank() || isLocalEndpoint(testConfig.baseUrl)) { "APIキーを入力してください" }
            val reply = callLlmJson(
                testConfig,
                """Reply ONLY with JSON: {"ok": true, "message": "connected"}""",
            ) ?: error("LLMからの応答が空でした")
            val obj = parseJsonObject(reply) ?: error("JSON形式の応答を取得できませんでした")
            val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
            if (ok) "接続成功 (${testConfig.model})" else "応答確認: $reply"
        }
    }

    private fun callLlmJson(cfg: Config, prompt: String): String? {
        return when (cfg.provider) {
            Provider.GEMINI -> callGemini(cfg, prompt)
            Provider.OPENAI_COMPATIBLE -> callOpenAiCompatible(cfg, prompt)
        }
    }

    private fun callGemini(cfg: Config, prompt: String): String? {
        val base = cfg.baseUrl.trimEnd('/').ifBlank { Provider.GEMINI.defaultBaseUrl }
        val url = "$base/models/${cfg.model.trim()}:generateContent?key=${cfg.apiKey.trim()}"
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
                put("maxOutputTokens", 180)
                put("responseMimeType", "application/json")
            }
        }.toString()

        val req = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()

        apiClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                Log.w(TAG, "Gemini HTTP ${resp.code}: ${body.take(200)}")
                return null
            }
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            val candidates = root["candidates"] as? JsonArray ?: return null
            val parts = candidates.firstOrNull()?.jsonObject
                ?.get("content")?.jsonObject
                ?.get("parts") as? JsonArray
                ?: return null
            return parts.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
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

        apiClient.newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                Log.w(TAG, "OpenAI-compat HTTP ${resp.code}: ${body.take(200)}")
                return null
            }
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            val choices = root["choices"] as? JsonArray ?: return null
            return choices.firstOrNull()?.jsonObject
                ?.get("message")?.jsonObject
                ?.get("content")?.jsonPrimitive?.contentOrNull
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

    private fun isLocalEndpoint(url: String): Boolean {
        val lower = url.lowercase()
        return "://localhost" in lower || "://127.0.0.1" in lower || "://192.168." in lower || "://10." in lower
    }
}
