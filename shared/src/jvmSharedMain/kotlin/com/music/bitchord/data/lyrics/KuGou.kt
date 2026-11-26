package com.music.bitchord.data.lyrics

import com.music.bitchord.data.ai.SmartMatchVerifier
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.text.Normalizer
import java.util.Base64
import kotlin.math.abs
import kotlin.math.min

/**
 * Line-synced lyrics from KuGou's public mobile/lyrics endpoints.
 *
 * Strictly verifies `songname`, `singername`, edition compatibility (`MIX`, `ソロ`,
 * `TV Size`, `Short`, `Live`, `Acoustic`), duration (±6s), and decoded LRC timestamp
 * bounds before accepting any candidate — eliminating the wrong-song bug caused by
 * ignoring title/singer metadata on KuGou search results.
 */
object KuGou {

    private const val DURATION_TOLERANCE_SECONDS = 6

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) return@withContext null

        val keyword = keyword(cleanTitle, cleanArtist, album)
        val seconds = (durationMs / 1000).toInt()

        // 1. Collect verified song-hash matches + keyword lyric search candidates
        val verifiedCandidates = LinkedHashMap<String, ScoredCandidate>()

        val matchingSongs = searchSongs(keyword, cleanTitle, cleanArtist, seconds).orEmpty()
        for ((songInfo, songScore) in matchingSongs.take(4)) {
            val found = searchLyrics(hash = songInfo.hash).orEmpty()
            for (cand in found) {
                val candScore = scoreLyricCandidate(cand, cleanTitle, cleanArtist, seconds, songFallback = songInfo)
                if (candScore != null) {
                    val key = "${cand.id}:${cand.accesskey}"
                    val total = candScore + songScore / 2
                    val prev = verifiedCandidates[key]
                    if (prev == null || total > prev.score) {
                        verifiedCandidates[key] = ScoredCandidate(cand, total, songInfo)
                    }
                }
            }
        }

        if (verifiedCandidates.isEmpty()) {
            val direct = searchLyrics(keyword = keyword, seconds = seconds).orEmpty()
            for (cand in direct) {
                val candScore = scoreLyricCandidate(cand, cleanTitle, cleanArtist, seconds, songFallback = null)
                    ?: continue
                val key = "${cand.id}:${cand.accesskey}"
                verifiedCandidates.putIfAbsent(key, ScoredCandidate(cand, candScore, null))
            }
        }

        val ranked = verifiedCandidates.values.sortedByDescending { it.score }
        if (ranked.isEmpty()) return@withContext null

        // Download top candidates and verify LRC sanity
        val downloaded = mutableListOf<Triple<ScoredCandidate, List<LyricLine>, Int?>>()
        for (item in ranked.take(3)) {
            val lrc = download(item.candidate.id, item.candidate.accesskey) ?: continue
            val lines = LrcLib.parseLrc(lrc).takeIf { it.isNotEmpty() } ?: continue
            if (!LyricsSanity.isValidLines(lines, durationMs)) continue
            val lastSec = lines.filterNot { it.isGap }.maxOfOrNull { it.timeMs }?.div(1000L)?.toInt()
            downloaded += Triple(item, lines, lastSec)
            if (downloaded.size == 1 && item.score >= 150 && !SmartMatchVerifier.isConfigured()) {
                return@withContext lines
            }
        }
        if (downloaded.isEmpty()) return@withContext null

        // Optional LLM verification for multi-candidate or borderline matches
        if (SmartMatchVerifier.isConfigured() && (downloaded.size > 1 || downloaded.first().first.score < 140)) {
            val llmInfos = downloaded.mapIndexed { idx, (scored, lines, lastSec) ->
                val cTitle = scored.candidate.song.ifBlank { scored.songInfo?.songname.orEmpty() }
                val cArtist = scored.candidate.singer.ifBlank { scored.songInfo?.singername.orEmpty() }
                val cDurSec = (scored.candidate.duration / 1000).takeIf { it > 0 }
                    ?: scored.songInfo?.duration?.takeIf { it > 0 }
                SmartMatchVerifier.LyricsCandidateInfo(
                    index = idx,
                    title = cTitle,
                    artist = cArtist,
                    album = scored.songInfo?.albumName.orEmpty(),
                    durationSec = cDurSec,
                    synced = true,
                    lastLineSec = lastSec,
                    snippet = lines.take(3).joinToString(" / ") { it.text },
                )
            }
            val chosen = SmartMatchVerifier.chooseBestLyricsCandidate(
                title = cleanTitle,
                artist = cleanArtist,
                durationMs = durationMs,
                album = album,
                candidates = llmInfos,
            )
            if (chosen != null) {
                if (chosen < 0) return@withContext null
                downloaded.getOrNull(chosen)?.let { return@withContext it.second }
            }
        }

        downloaded.first().second
    }

    /**
     * Searches KuGou songs and strictly filters by title, edition compatibility,
     * artist agreement, and duration before returning candidate hashes.
     */
    private fun searchSongs(
        keyword: Keyword,
        targetTitle: String,
        targetArtist: String,
        seconds: Int,
    ): List<Pair<SearchSongResponse.Info, Int>>? {
        val url = "https://mobileservice.kugou.com/api/v3/search/song".toHttpUrl().newBuilder()
            .addQueryParameter("version", "9108")
            .addQueryParameter("plat", "0")
            .addQueryParameter("pagesize", "10")
            .addQueryParameter("showtype", "0")
            .addQueryParameter("keyword", keyword.query)
            .build()
        val body = lyricsGet(url.toString()) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<SearchSongResponse>(body) }.getOrNull()
        return response?.data?.info.orEmpty()
            .mapNotNull { info ->
                val score = matchScore(
                    candTitle = info.songname.ifBlank { info.filename.substringAfter(" - ", info.filename) },
                    candArtist = info.singername.ifBlank { info.filename.substringBefore(" - ", "") },
                    candDurationSec = info.duration.takeIf { it > 0 },
                    targetTitle = targetTitle,
                    targetArtist = targetArtist,
                    targetDurationSec = seconds.takeIf { it > 0 },
                ) ?: return@mapNotNull null
                info to score
            }
            .sortedByDescending { it.second }
    }

    private fun scoreLyricCandidate(
        cand: Candidate,
        targetTitle: String,
        targetArtist: String,
        targetSeconds: Int,
        songFallback: SearchSongResponse.Info?,
    ): Int? {
        val candTitle = cand.song.ifBlank { songFallback?.songname.orEmpty() }
        val candArtist = cand.singer.ifBlank { songFallback?.singername.orEmpty() }
        val candDurSec = (cand.duration / 1000).takeIf { it > 0 }
            ?: songFallback?.duration?.takeIf { it > 0 }
        val base = matchScore(
            candTitle = candTitle,
            candArtist = candArtist,
            candDurationSec = candDurSec,
            targetTitle = targetTitle,
            targetArtist = targetArtist,
            targetDurationSec = targetSeconds.takeIf { it > 0 },
        ) ?: return null
        return base + (cand.score.coerceIn(0, 60) / 3)
    }

    internal fun matchScore(
        candTitle: String,
        candArtist: String,
        candDurationSec: Int?,
        targetTitle: String,
        targetArtist: String,
        targetDurationSec: Int?,
    ): Int? {
        val normTarget = normalizeCore(targetTitle)
        val normCand = normalizeCore(candTitle)
        if (normTarget.isEmpty() || normCand.isEmpty()) return null

        val targetRomaji = TrackMatcher.romajiOf(normTarget)
        val candRomaji = TrackMatcher.romajiOf(normCand)

        val titleExact = normCand == normTarget
        val titleRomaji = !titleExact && targetRomaji.isNotEmpty() && targetRomaji == candRomaji
        val titleContained = !titleExact && !titleRomaji &&
            normTarget.length >= 4 && normCand.length >= 4 &&
            (normCand.contains(normTarget) || normTarget.contains(normCand))
        if (!titleExact && !titleRomaji && !titleContained) return null

        // Enforce edition/version compatibility (Original vs MIX / Solo / TV Size / Short / Acoustic / Live)
        if (!TrackMatcher.areEditionsCompatible(targetTitle, candTitle, targetArtist, candArtist)) {
            return null
        }

        // Duration check
        val drift = if (targetDurationSec != null && candDurationSec != null) {
            abs(candDurationSec - targetDurationSec)
        } else {
            null
        }
        if (drift != null && drift > DURATION_TOLERANCE_SECONDS) return null

        // Artist check
        val artistMatches = targetArtist.isBlank() ||
            TrackMatcher.sharesArtist(targetArtist, candArtist) ||
            sharesNormalizedArtist(targetArtist, candArtist)
        if (!artistMatches) {
            // Allow artist script differences (e.g. Japanese artist translated/romanized in Chinese DB)
            // ONLY when title is an exact match AND duration matches within 3 seconds.
            if (!(titleExact && drift != null && drift <= 3)) return null
        }

        var score = when {
            titleExact -> 80
            titleRomaji -> 65
            else -> 40
        }
        if (artistMatches && targetArtist.isNotBlank()) score += 50
        if (drift != null) {
            score += (DURATION_TOLERANCE_SECONDS - drift) * 5
        }
        return score
    }

    private fun sharesNormalizedArtist(a: String, b: String): Boolean {
        val na = normalizeCore(a)
        val nb = normalizeCore(b)
        if (na.length < 2 || nb.length < 2) return false
        if (na == nb) return true
        val ra = TrackMatcher.romajiOf(na)
        val rb = TrackMatcher.romajiOf(nb)
        return ra.length >= 2 && rb.length >= 2 && (ra == rb || ra.contains(rb) || rb.contains(ra))
    }

    private fun normalizeCore(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)
            .replace(Regex("""[(（\[【「『].*?[)）\]】」』]"""), " ")
            .lowercase()
            .replace(Regex("""[\s!！?？,、.&＆/／・×~〜\-ー'"`’”♣♠♥♦♪♫★☆]+"""), "")

    private fun searchLyrics(hash: String? = null, keyword: Keyword? = null, seconds: Int = -1): List<Candidate>? {
        val builder = "https://lyrics.kugou.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("ver", "1")
            .addQueryParameter("man", "yes")
            .addQueryParameter("client", "pc")
        when {
            hash != null -> builder.addQueryParameter("hash", hash)
            keyword != null -> {
                builder.addQueryParameter("keyword", keyword.query)
                if (seconds > 0) builder.addQueryParameter("duration", (seconds * 1000).toString())
            }
            else -> return null
        }
        val body = lyricsGet(builder.build().toString()) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<SearchLyricsResponse>(body) }.getOrNull()
        return response?.candidates
    }

    private fun download(id: String, accessKey: String): String? {
        val url = "https://lyrics.kugou.com/download".toHttpUrl().newBuilder()
            .addQueryParameter("fmt", "lrc")
            .addQueryParameter("charset", "utf8")
            .addQueryParameter("client", "pc")
            .addQueryParameter("ver", "1")
            .addQueryParameter("id", id)
            .addQueryParameter("accesskey", accessKey)
            .build()
        val body = lyricsGet(url.toString()) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<DownloadResponse>(body) }.getOrNull()
            ?: return null
        val decoded = runCatching {
            Base64.getDecoder().decode(response.content).toString(Charsets.UTF_8)
        }.getOrNull() ?: return null
        if (LyricsSanity.isGarbledOrBinary(decoded)) return null
        return decoded.stripCredits().takeUnless { it.isInstrumentalNotice() }
    }

    private fun keyword(title: String, artist: String, album: String?) = Keyword(
        buildString {
            append(title.stripParenthetical())
            append(" - ")
            append(artist.stripParenthetical())
            if (!album.isNullOrBlank()) {
                append(' ')
                append(album)
            }
        },
    )

    private fun String.stripParenthetical(): String =
        replace(Regex("""[(（].*?[)）]"""), "").trim().ifBlank { this }

    fun String.stripCredits(): String {
        val lines = lineSequence().filter { STAMPED.matches(it) }.toList()
        if (lines.isEmpty()) return ""
        val headLimit = min(30, lines.lastIndex)
        val headCut = (headLimit downTo 0).firstOrNull { CREDIT.matches(lines[it]) }?.let { it + 1 } ?: 0
        val body = lines.drop(headCut)
        val tailLimit = min(30, body.lastIndex)
        val tailCut = (0..tailLimit).firstOrNull { CREDIT.matches(body[body.lastIndex - it]) }?.let { it + 1 } ?: 0
        return body.dropLast(tailCut).joinToString("\n")
    }

    fun String.isInstrumentalNotice(): Boolean {
        val lines = lineSequence().map { it.replace(STAMP, "").trim() }.filter { it.isNotEmpty() }.toList()
        return lines.isNotEmpty() && lines.all { INSTRUMENTAL.containsMatchIn(it) }
    }

    fun isInstrumentalNotice(lines: List<LyricLine>): Boolean {
        val sung = lines.map { it.text.trim() }.filter { it.isNotEmpty() }
        return sung.isNotEmpty() && sung.all { INSTRUMENTAL.containsMatchIn(it) }
    }

    private val STAMP = Regex("""\[\d{2}:\d{2}\.\d{2,3}]""")
    private val INSTRUMENTAL = Regex("""纯音乐.*欣赏""")
    private val STAMPED = Regex("""\[\d{2}:\d{2}\.\d{2,3}].*""")
    private val CREDIT = Regex(""".+][^\[]+[:：].+""")

    private class Keyword(val query: String)

    private data class ScoredCandidate(
        val candidate: Candidate,
        val score: Int,
        val songInfo: SearchSongResponse.Info?,
    )

    @Serializable
    private data class SearchSongResponse(val data: Data? = null) {
        @Serializable
        data class Data(val info: List<Info> = emptyList())

        @Serializable
        data class Info(
            val hash: String,
            val duration: Int = -1,
            val songname: String = "",
            val singername: String = "",
            @SerialName("album_name") val albumName: String = "",
            val filename: String = "",
        )
    }

    @Serializable
    private data class SearchLyricsResponse(val candidates: List<Candidate> = emptyList())

    @Serializable
    private data class Candidate(
        val id: String,
        val accesskey: String,
        val song: String = "",
        val singer: String = "",
        val duration: Int = 0,
        val score: Int = 0,
    )

    @Serializable
    private data class DownloadResponse(val content: String = "")
}
