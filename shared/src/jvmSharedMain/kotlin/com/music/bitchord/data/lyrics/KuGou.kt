package com.music.bitchord.data.lyrics

import com.music.bitchord.data.ai.SmartMatchVerifier
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.ByteArrayInputStream
import java.text.Normalizer
import java.util.Base64
import java.util.zip.InflaterInputStream
import kotlin.math.abs
import kotlin.math.min

/**
 * Word-synced (`KRC`) and line-synced (`LRC`) lyrics from KuGou's public
 * mobile/lyrics endpoints.
 *
 * Prefers character-by-character `fmt=krc` (decrypted from `krc1` + 16-byte XOR
 * + zlib), falling back to `fmt=lrc` when KRC is unavailable.
 *
 * Strictly verifies `songname`, `singername`, edition compatibility (`MIX`, `ソロ`,
 * `TV Size`, `Short`, `Live`, `Acoustic`), cover/variant exclusions, voice-actor
 * tokens (`CV.xxx`), duration (±6s), and decoded timestamp bounds before accepting
 * any candidate.
 */
object KuGou {

    private const val DURATION_TOLERANCE_SECONDS = 6

    private val KRC_KEY = intArrayOf(
        64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206, 210, 110, 105,
    )

    private val COVER_OR_VARIANT_MARKERS = Regex(
        """(?i)(翻自|翻唱|cover|オルゴール|music\s*box|八音盒|伴奏|off\s*vocal|instrumental|カラオケ|karaoke|piano\s*ver|ピアノ|guitar\s*ver|remix|dj版|sped\s*up|nightcore|8d|mashup)""",
    )

    private val KRC_LINE = Regex("""^\[(\d{1,8}),(\d{1,8})](.*)$""")
    private val KRC_WORD_TOKEN = Regex("""<(\d{1,8}),(\d{1,8}),\d{1,8}>""")
    private val KRC_OFFSET_TAG = Regex("""^\[offset:(-?\d+)]$""", RegexOption.IGNORE_CASE)
    private val KRC_META_TAG = Regex("""^\[(?:id|ar|ti|by|hash|al|sign|qq|total|language):.*]$""", RegexOption.IGNORE_CASE)

    private val CREDIT_LINE = Regex(
        """^(?:作[词詞]|填[词詞]|[词詞]\s*曲|[词詞]|作\s*曲|曲|[编編]\s*曲|制作人?|監[制製]|监制|混音|母[带帶]|[录錄]音|演唱|原唱|和声|合声|吉他|贝斯|鼓|键盘|弦乐|出品|发行|企画|企划|统筹|鸣谢|OP|SP|Lyrics?\s*by|Composed?\s*by|Arranged?\s*by|Produced?\s*by|Vocal)\s*[:：/\-].*$""",
        RegexOption.IGNORE_CASE,
    )

    private val HEADER_TITLE_ARTIST = Regex("""^.{1,80}\s+-\s+.{1,80}$""")

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) return@withContext null

        val strippedTitle = cleanTitle.stripParenthetical()
        val artistTokens = NetEaseLyrics.extractArtistTokens(cleanArtist)
        val primaryArtist = artistTokens.firstOrNull().orEmpty().ifBlank { cleanArtist.stripParenthetical() }
        val secondaryArtist = artistTokens.getOrNull(1)
        val seconds = (durationMs / 1000).toInt()

        val verifiedCandidates = LinkedHashMap<String, ScoredCandidate>()

        fun collectSongs(query: String) {
            if (query.isBlank()) return
            val matchingSongs = searchSongs(Keyword(query), cleanTitle, cleanArtist, seconds).orEmpty()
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
        }

        fun hasStrongCandidate(): Boolean =
            verifiedCandidates.values.any { it.score >= 140 }

        // 1. Primary query: title + primary artist
        val primaryKeyword = buildString {
            append(strippedTitle)
            if (primaryArtist.isNotEmpty()) {
                append(' ')
                append(primaryArtist)
            }
        }
        collectSongs(primaryKeyword)

        // 2. Secondary CV / voice-actor token query when no strong hit yet
        if (!hasStrongCandidate() && !secondaryArtist.isNullOrBlank()) {
            collectSongs("$strippedTitle $secondaryArtist")
        }

        // 3. Title + artist + album query (legacy shape) when still missing
        if (!hasStrongCandidate() && !album.isNullOrBlank()) {
            collectSongs(keyword(cleanTitle, cleanArtist, album).query)
        }

        // 4. Title-only fallback when artist-scoped queries didn't hit a strong candidate
        if (!hasStrongCandidate()) {
            collectSongs(strippedTitle)
        }

        // 5. Direct keyword lyric search fallback
        if (verifiedCandidates.isEmpty()) {
            val direct = searchLyrics(keyword = keyword(cleanTitle, cleanArtist, album), seconds = seconds).orEmpty()
            for (cand in direct) {
                val candScore = scoreLyricCandidate(cand, cleanTitle, cleanArtist, seconds, songFallback = null)
                    ?: continue
                val key = "${cand.id}:${cand.accesskey}"
                verifiedCandidates.putIfAbsent(key, ScoredCandidate(cand, candScore, null))
            }
        }

        val ranked = verifiedCandidates.values.sortedByDescending { it.score }
        if (ranked.isEmpty()) return@withContext null

        // Download top candidates (preferring KRC word-sync) and verify sanity
        val downloaded = mutableListOf<Triple<ScoredCandidate, List<LyricLine>, Int?>>()
        for (item in ranked.take(3)) {
            val lines = downloadLines(item.candidate.id, item.candidate.accesskey) ?: continue
            if (isInstrumentalNotice(lines)) continue
            if (!LyricsSanity.isValidLines(lines, durationMs)) continue
            val lastSec = lines.filterNot { it.isGap }.maxOfOrNull { it.timeMs }?.div(1000L)?.toInt()
            downloaded += Triple(item, lines, lastSec)
            if (lines.any { it.isWordSynced } && item.score >= 145 && !SmartMatchVerifier.isConfigured()) {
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
                    synced = lines.any { it.timeMs > 0L },
                    lastLineSec = lastSec,
                    snippet = lines.filterNot { it.isGap }.take(3).joinToString(" / ") { it.text },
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

        downloaded.sortedWith(
            compareByDescending<Triple<ScoredCandidate, List<LyricLine>, Int?>> {
                it.second.any(LyricLine::isWordSynced)
            }.thenByDescending { it.first.score },
        ).first().second
    }

    /**
     * Decrypts a KuGou `krc1` binary payload (4-byte `"krc1"` header + 16-byte XOR + zlib).
     */
    internal fun decryptKrc(raw: ByteArray): String? {
        if (raw.size <= 4) return null
        if (raw[0] != 0x6B.toByte() || raw[1] != 0x72.toByte() ||
            raw[2] != 0x63.toByte() || raw[3] != 0x31.toByte()
        ) {
            return null
        }
        val xored = ByteArray(raw.size - 4)
        for (i in xored.indices) {
            xored[i] = (raw[i + 4].toInt() xor KRC_KEY[i % KRC_KEY.size]).toByte()
        }
        val inflated = runCatching {
            InflaterInputStream(ByteArrayInputStream(xored)).use { it.readBytes() }
        }.getOrNull() ?: return null
        val decoded = inflated.toString(Charsets.UTF_8)
        if (LyricsSanity.isGarbledOrBinary(decoded)) return null
        return decoded
    }

    /**
     * Parses KuGou KRC (`[lineStartMs,lineDurMs]<wordOffsetMs,wordDurMs,0>text...`).
     *
     * Note: KRC word offsets are **relative** to `lineStartMs` (unlike NetEase YRC,
     * which stores absolute timestamps).
     */
    internal fun parseKrc(raw: String): List<LyricLine> {
        var offsetShiftMs = 0L
        val rawLines = ArrayList<LyricLine>()

        for (sourceLine in raw.lineSequence()) {
            val trimmed = sourceLine.trim()
            if (trimmed.isEmpty()) continue
            val offsetMatch = KRC_OFFSET_TAG.matchEntire(trimmed)
            if (offsetMatch != null) {
                offsetShiftMs = -(offsetMatch.groupValues[1].toLongOrNull() ?: 0L)
                continue
            }
            if (KRC_META_TAG.matches(trimmed)) continue

            val lineMatch = KRC_LINE.matchEntire(trimmed) ?: continue
            val lineStartRaw = lineMatch.groupValues[1].toLongOrNull() ?: continue
            val lineDur = lineMatch.groupValues[2].toLongOrNull() ?: 0L
            val body = lineMatch.groupValues[3]
            val lineStartShifted = (lineStartRaw + offsetShiftMs).coerceAtLeast(0L)
            val sungUntil = if (lineDur > 0L) (lineStartShifted + lineDur) else null

            val tokens = KRC_WORD_TOKEN.findAll(body).toList()
            if (tokens.isEmpty()) {
                val plain = EnhancedLrc.decodeEntities(body).trim()
                if (plain.isNotEmpty() && !INSTRUMENTAL.containsMatchIn(plain)) {
                    rawLines += LyricLine(
                        timeMs = lineStartShifted,
                        text = plain,
                        sungUntilMs = sungUntil,
                    )
                }
                continue
            }

            val runs = ArrayList<TimedRun>(tokens.size)
            for (i in tokens.indices) {
                val tok = tokens[i]
                val wordOffsetMs = tok.groupValues[1].toLongOrNull() ?: continue
                val wordDurMs = tok.groupValues[2].toLongOrNull() ?: 0L
                val textStart = tok.range.last + 1
                val textEnd = if (i + 1 < tokens.size) tokens[i + 1].range.first else body.length
                if (textStart >= textEnd) continue
                val piece = EnhancedLrc.decodeEntities(body.substring(textStart, textEnd))
                if (piece.isEmpty()) continue
                val absStart = (lineStartRaw + wordOffsetMs + offsetShiftMs).coerceAtLeast(0L)
                val absEnd = (absStart + wordDurMs.coerceAtLeast(0L)).coerceAtLeast(absStart)
                runs += TimedRun(absStart, absEnd, piece)
            }

            val lineText = runs.joinToString("") { it.raw }.trim()
            if (lineText.isEmpty() || INSTRUMENTAL.containsMatchIn(lineText)) continue

            val words = wordsFromRuns(runs)
            val distinctStarts = runs.filter { it.raw.isNotBlank() }.map { it.startMs }.distinct().size
            rawLines += when {
                (words.size == 1 && runs.size == 1 && lineText.length > 4) ||
                    (words.size > 1 && distinctStarts <= 1 && lineText.length > 4) -> {
                    LyricLine(
                        timeMs = lineStartShifted,
                        text = lineText,
                        sungUntilMs = sungUntil,
                    )
                }
                words.isNotEmpty() -> {
                    val startMs = minOf(lineStartShifted, words.first().startMs)
                    val endMs = maxOf(sungUntil ?: 0L, words.last().endMs).takeIf { it > startMs }
                    LyricLine(
                        timeMs = startMs,
                        text = lineText,
                        words = words,
                        sungUntilMs = endMs,
                    )
                }
                else -> LyricLine(
                    timeMs = lineStartShifted,
                    text = lineText,
                    sungUntilMs = sungUntil,
                )
            }
        }

        val cleaned = stripCreditLines(rawLines)
        if (cleaned.isEmpty() || isInstrumentalNotice(cleaned)) return emptyList()
        return cleaned.sortedBy { it.timeMs }.withInstrumentalGaps()
    }

    private fun stripCreditLines(lines: List<LyricLine>): List<LyricLine> {
        if (lines.isEmpty()) return emptyList()
        val headLimit = min(20, lines.lastIndex)
        var headCut = 0
        for (i in 0..headLimit) {
            val line = lines[i]
            val txt = line.text.trim()
            val isHeader = i <= 1 && line.timeMs <= 5_000L && lines.size > 3 && HEADER_TITLE_ARTIST.matches(txt)
            if (txt.isEmpty() || CREDIT_LINE.matches(txt) || isHeader) {
                headCut = i + 1
            } else {
                break
            }
        }
        val afterHead = lines.drop(headCut)
        if (afterHead.isEmpty()) return emptyList()
        val tailLimit = min(15, afterHead.lastIndex)
        var tailDrop = 0
        for (i in 0..tailLimit) {
            val txt = afterHead[afterHead.lastIndex - i].text.trim()
            if (txt.isEmpty() || CREDIT_LINE.matches(txt)) {
                tailDrop = i + 1
            } else {
                break
            }
        }
        return afterHead.dropLast(tailDrop)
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

        // Reject fan covers / music box / instrumental / DJ uploads when target is not one.
        val targetIsCoverOrVariant = COVER_OR_VARIANT_MARKERS.containsMatchIn(targetTitle)
        if (!targetIsCoverOrVariant && COVER_OR_VARIANT_MARKERS.containsMatchIn("$candTitle $candArtist")) {
            return null
        }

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

        // Artist check (including CV voice-actor tokens like "天王寺璃奈 (CV.田中ちえ美)" -> "田中ちえ美")
        val targetTokens = NetEaseLyrics.extractArtistTokens(targetArtist)
        val artistMatches = targetArtist.isBlank() ||
            TrackMatcher.sharesArtist(targetArtist, candArtist) ||
            sharesNormalizedArtist(targetArtist, candArtist) ||
            targetTokens.any { token ->
                TrackMatcher.sharesArtist(token, candArtist) || sharesNormalizedArtist(token, candArtist)
            }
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

    private fun downloadLines(id: String, accessKey: String): List<LyricLine>? {
        // 1. Try KRC word-synced karaoke format first
        val krcContent = downloadRawContent(id, accessKey, fmt = "krc")
        if (krcContent != null) {
            val krcBytes = runCatching { Base64.getDecoder().decode(krcContent) }.getOrNull()
            val krcText = krcBytes?.let(::decryptKrc)
            if (!krcText.isNullOrBlank()) {
                val parsed = parseKrc(krcText)
                if (parsed.any { it.isWordSynced } || parsed.any { !it.isGap }) {
                    return parsed
                }
            }
        }

        // 2. Fallback to line-synced LRC
        val lrc = download(id, accessKey) ?: return null
        return LrcLib.parseLrc(lrc).takeIf { it.isNotEmpty() }
    }

    private fun downloadRawContent(id: String, accessKey: String, fmt: String): String? {
        val url = "https://lyrics.kugou.com/download".toHttpUrl().newBuilder()
            .addQueryParameter("fmt", fmt)
            .addQueryParameter("charset", "utf8")
            .addQueryParameter("client", "pc")
            .addQueryParameter("ver", "1")
            .addQueryParameter("id", id)
            .addQueryParameter("accesskey", accessKey)
            .build()
        val body = lyricsGet(url.toString()) ?: return null
        val response = runCatching { lyricsJson.decodeFromString<DownloadResponse>(body) }.getOrNull()
            ?: return null
        return response.content.takeIf { it.isNotBlank() }
    }

    private fun download(id: String, accessKey: String): String? {
        val content = downloadRawContent(id, accessKey, fmt = "lrc") ?: return null
        val decoded = runCatching {
            Base64.getDecoder().decode(content).toString(Charsets.UTF_8)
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
