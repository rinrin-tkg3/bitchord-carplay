package com.music.bitchord.data.lyrics

import com.music.bitchord.data.Http
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Shared plumbing for the lyric providers.
 *
 * They are all raced against each other by [LyricsRepository], so a provider
 * that hangs holds up the whole lookup. [LYRICS_TIMEOUT_SECONDS] is deliberately
 * far shorter than [Http]'s stream-oriented timeouts: a lyric that arrives
 * after the second chorus is of no use to anyone, and the fallbacks behind it
 * are the better answer.
 */
private const val LYRICS_TIMEOUT_SECONDS = 6L

internal const val LYRICS_AGENT = "BitChord (https://github.com/bitchord)"

val lyricsJson = Json { ignoreUnknownKeys = true; isLenient = true }

private val client by lazy {
    // Derived from the credential-free transport client, so the connection pool and
    // IPv4-preferred DNS stay common without ever forwarding WebDAV credentials.
    Http.transportClient.newBuilder()
        .callTimeout(LYRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(3, TimeUnit.SECONDS)
        .build()
}

// PaxSenix's authenticated routes often have to query an upstream catalogue
// before answering. Keep the fast deadline for the ordinary providers, but
// match PaxSenix's own client timeout here so valid requests are not discarded
// while its backend is still resolving a track.
private val authenticatedClient by lazy {
    client.newBuilder()
        .callTimeout(15, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()
}

/** Body of a successful GET, or null for any failure at all. */
internal fun lyricsGet(url: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
    val builder = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/json")
    for ((k, v) in headers) {
        builder.header(k, v)
    }
    client.newCall(builder.build()).execute().use { response ->
        if (response.isSuccessful) response.body?.string() else null
    }
}.getOrNull()

/** Raw bytes of a successful GET (e.g. compressed/binary lyric formats like KuWo LRCX). */
internal fun lyricsGetBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray? = runCatching {
    val builder = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
    for ((k, v) in headers) {
        builder.header(k, v)
    }
    client.newCall(builder.build()).execute().use { response ->
        if (response.isSuccessful) response.body?.bytes() else null
    }
}.getOrNull()

/** Body of a successful GET using the longer timeout client (e.g. cached index files). */
internal fun lyricsGetLong(url: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
    val builder = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/json")
    for ((k, v) in headers) {
        builder.header(k, v)
    }
    authenticatedClient.newCall(builder.build()).execute().use { response ->
        if (response.isSuccessful) response.body?.string() else null
    }
}.getOrNull()

/** Body of a successful UTF-8 form-urlencoded POST, or null for any failure at all. */
internal fun lyricsPostForm(
    url: String,
    form: Map<String, String>,
    headers: Map<String, String> = emptyMap(),
): String? = runCatching {
    val bodyBuilder = FormBody.Builder(Charsets.UTF_8)
    for ((key, value) in form) {
        bodyBuilder.add(key, value)
    }
    val builder = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/xml, text/xml, */*")
    for ((k, v) in headers) {
        builder.header(k, v)
    }
    val request = builder.post(bodyBuilder.build()).build()
    client.newCall(request).execute().use { response ->
        if (response.isSuccessful) response.body?.bytes()?.toString(Charsets.UTF_8) else null
    }
}.getOrNull()

/** Body of an authenticated provider GET without service-specific browser headers. */
internal fun lyricsGetBearer(url: String, bearer: String): String? = runCatching {
    if (bearer.isBlank()) return null
    val request = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/json, text/plain, */*")
        .header("Authorization", "Bearer $bearer")
        .build()
    authenticatedClient.newCall(request).execute().use { response ->
        if (response.isSuccessful) response.body?.string() else null
    }
}.getOrNull()

/**
 * [lyricsGet], with a bearer token and the headers Apple's own web player
 * sends alongside one — `amp-api.music.apple.com` answers a token with no
 * `Origin` at all the same way it answers a wrong one, with a 403.
 */
internal fun lyricsGetAuthorized(url: String, bearer: String): String? = runCatching {
    val request = Request.Builder().url(url)
        .header("User-Agent", LYRICS_AGENT)
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $bearer")
        .header("Origin", "https://music.apple.com")
        .header("Referer", "https://music.apple.com/")
        .build()
    client.newCall(request).execute().use { response ->
        if (response.isSuccessful) response.body?.string() else null
    }
}.getOrNull()
