package com.music.bitchord.data.lyrics

import com.music.bitchord.data.ai.SmartMatchVerifier
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.min

/**
 * Word-synced (`YRC`) and line-synced (`LRC`) lyrics from NetEase Cloud Music (網易雲音楽).
 *
 * Uses NetEase's unauthenticated search (`/api/cloudsearch/pc`) and v1 lyric endpoint
 * (`/api/song/lyric/v1?lv=-1&kv=-1&tv=-1&rv=-1&yv=-1`), preferring word-by-word `yrc`
 * over line-synced `lrc`.
 *
 * Safeguards:
 * - Rejects fan covers, music-box / piano / instrumental uploads (`翻自`, `翻唱`,
 *   `Cover`, `オルゴール`, `伴奏`, `Off Vocal`, etc.) unless the target track itself
 *   carries those markers.
 * - Extracts both character and voice-actor tokens (`CV.xxx`) so anime/character songs
 *   match cleanly even when NetEase credits the voice actor directly.
 * - Strips JSON metadata lines (`{"t":...,"c":[...]}`) and leading/trailing credit
 *   rows (`作词 : ...`, `作曲 : ...`, `编曲 : ...`), and slices YRC runs between
 *   timestamps so parentheses inside lyric text (`(Movin' On)`) are never dropped.
 */
object NetEaseLyrics {

    private const val SEARCH_ENDPOINT = "https://music.163.com/api/cloudsearch/pc"
    private const val LYRIC_ENDPOINT = "https://music.163.com/api/song/lyric/v1"
    private const val DURATION_MAX_DRIFT_MS = 10_000L

    private val REQUEST_HEADERS = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
        "Referer" to "https://music.163.com/",
        "Accept" to "application/json, text/plain, */*",
    )

    private val PLACEHOLDER_ARTISTS = setOf(
        "曲", "song", "video", "動画", "unknown artist", "various artists",
    )

    private val COVER_OR_VARIANT_MARKERS = Regex(
        """(?i)(翻自|翻唱|cover|オルゴール|music\s*box|八音盒|伴奏|off\s*vocal|instrumental|カラオケ|karaoke|piano\s*ver|ピアノ|guitar\s*ver|remix|dj版|sped\s*up|nightcore|8d|mashup)""",
    )

    private val YRC_LINE = Regex("""^\[(\d{1,8}),(\d{1,8})](.*)$""")
    private val YRC_TOKEN = Regex("""\((\d{1,8}),(\d{1,8})(?:,\d{1,8})?\)""")

    private val CREDIT_LINE = Regex(
        """^(?:作[词詞]|填[词詞]|[词詞]\s*曲|作\s*曲|[编編]\s*曲|制作人?|監[制製]|监制|混音|母[带帶]|[录錄]音|演唱|原唱|和声|合声|吉他|贝斯|鼓|键盘|弦乐|出品|发行|企画|企划|统筹|鸣谢|OP|SP|Lyrics?\s*by|Composed?\s*by|Arranged?\s*by|Produced?\s*by|Vocal)\s*[:：/\-].*$""",
        RegexOption.IGNORE_CASE,
    )

    private val PURE_MUSIC_NOTICE = Regex(
        """(?i)^(纯音乐[，,、\s]*请欣赏|純音樂[，,、\s]*請欣賞|pure\s*music|此歌曲为没有填词的纯音乐.*|instrumental)$""",
    )

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        val rawArtist = artist.trim()
        val cleanArtist = if (rawArtist.lowercase() in PLACEHOLDER_ARTISTS) "" else rawArtist
        if (cleanTitle.isEmpty()) return@withContext null

        val strippedTitle = cleanTitle.stripBrackets()
        val artistTokens = extractArtistTokens(cleanArtist)

        val collected = LinkedHashMap<Long, SearchSong>()
        fun collect(query: String) {
            if (query.isBlank()) return
            for (song in searchSongs(query)) {
                if (song.id > 0L) collected.putIfAbsent(song.id, song)
            }
        }

        fun hasStrongCandidate(): Boolean {
            val top = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
                .firstOrNull() ?: return false
            return top.score >= 150
        }

        // 1. Exact title + primary artist (or full artist when short)
        val primaryArtist = artistTokens.firstOrNull().orEmpty()
        if (primaryArtist.isNotEmpty()) {
            collect("$cleanTitle $primaryArtist")
        }
        // 2. If a voice actor / secondary artist token exists (e.g. CV.田中ちえ美), query with it too
        val secondaryArtist = artistTokens.getOrNull(1)
        if (!hasStrongCandidate() && !secondaryArtist.isNullOrBlank()) {
            collect("$strippedTitle $secondaryArtist")
        }
        // 3. Bracket-stripped title + artist when different
        if (!hasStrongCandidate() && strippedTitle != cleanTitle && primaryArtist.isNotEmpty()) {
            collect("$strippedTitle $primaryArtist")
        }
        // 4. Title-only fallback when artist-scoped queries didn't yield a strong hit
        val initial = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
        if (initial.isEmpty() || initial.first().score < 120) {
            for (qTitle in listOf(cleanTitle, strippedTitle, strippedTitle.nfkc()).distinct()) {
                collect(qTitle)
                if (hasStrongCandidate()) break
            }
        }

        val ranked = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
        if (ranked.isEmpty()) return@withContext null

        // Check up to 3 top-scoring candidates: on NetEase the same track often has both
        // a single and album release where one carries YRC word-sync and the other only LRC.
        val decoded = mutableListOf<DecodedCandidate>()
        for (item in ranked.take(3)) {
            val lines = fetchAndParseLyric(item.song.id) ?: continue
            if (KuGou.isInstrumentalNotice(lines)) continue
            if (!LyricsSanity.isValidLines(lines, durationMs)) continue
            val syncTier = syncTierOf(lines)
            val lastSec = lines.filterNot { it.isGap }.maxOfOrNull { it.timeMs }?.div(1000L)?.toInt()
            decoded += DecodedCandidate(item, lines, syncTier, lastSec)
            if (syncTier == SYNC_TIER_WORD && item.score >= 145) break
        }
        if (decoded.isEmpty()) return@withContext null

        if (SmartMatchVerifier.isConfigured() && (decoded.size > 1 || decoded.first().scored.score < 150)) {
            val llmInfos = decoded.mapIndexed { idx, cand ->
                SmartMatchVerifier.LyricsCandidateInfo(
                    index = idx,
                    title = cand.scored.song.name,
                    artist = cand.scored.song.artists.joinToString(", ") { it.name },
                    album = cand.scored.song.album?.name.orEmpty(),
                    durationSec = cand.scored.song.durationMs.takeIf { it > 0L }?.div(1000L)?.toInt(),
                    synced = cand.syncTier > SYNC_TIER_PLAIN,
                    lastLineSec = cand.lastLineSec,
                    snippet = cand.lines.filterNot { it.isGap }.take(3).joinToString(" / ") { it.text },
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
                decoded.getOrNull(chosen)?.let { return@withContext it.lines }
            }
        }

        decoded.sortedWith(
            compareByDescending<DecodedCandidate> { it.syncTier }
                .thenByDescending { it.scored.score },
        ).first().lines
    }

    private fun searchSongs(query: String): List<SearchSong> {
        val body = lyricsPostForm(
            url = SEARCH_ENDPOINT,
            form = mapOf(
                "s" to query,
                "type" to "1",
                "offset" to "0",
                "limit" to "10",
            ),
            headers = REQUEST_HEADERS,
        ) ?: return emptyList()
        val parsed = runCatching { lyricsJson.decodeFromString<SearchEnvelope>(body) }.getOrNull()
            ?: return emptyList()
        if (parsed.code != 200) return emptyList()
        return parsed.result?.songs.orEmpty()
    }

    private fun fetchAndParseLyric(songId: Long): List<LyricLine>? {
        val url = LYRIC_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("id", songId.toString())
            .addQueryParameter("lv", "-1")
            .addQueryParameter("kv", "-1")
            .addQueryParameter("tv", "-1")
            .addQueryParameter("rv", "-1")
            .addQueryParameter("yv", "-1")
            .build()
        val body = lyricsGet(url.toString(), headers = REQUEST_HEADERS) ?: return null
        val parsed = runCatching { lyricsJson.decodeFromString<LyricEnvelope>(body) }.getOrNull()
            ?: return null
        if (parsed.code != 200 || parsed.nolyric || parsed.uncollected) return null

        val yrcRaw = parsed.yrc?.lyric?.takeIf { it.isNotBlank() }
        if (yrcRaw != null) {
            val yrcLines = parseYrc(yrcRaw)
            if (yrcLines.any { it.isWordSynced }) return yrcLines
            if (yrcLines.any { it.timeMs > 0L }) return yrcLines
        }

        val lrcRaw = parsed.lrc?.lyric?.takeIf { it.isNotBlank() } ?: return null
        return parseLrc(lrcRaw)
    }

    /**
     * Parses NetEase YRC (`[lineStartMs,lineDurMs](wordStartMs,wordDurMs,0)text...`).
     *
     * Slices literal text strictly between consecutive timing tokens so parenthesized
     * lyrics such as `(Movin' On)` or `(うーわ!)` remain intact, ignores JSON metadata
     * rows (`{"t":0,"c":[...]}`), and strips leading/trailing credit rows.
     */
    internal fun parseYrc(raw: String): List<LyricLine> {
        val parsed = ArrayList<LyricLine>()
        for (sourceLine in raw.lineSequence()) {
            val trimmed = sourceLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("{")) continue
            val lineMatch = YRC_LINE.matchEntire(trimmed) ?: continue
            val lineStart = lineMatch.groupValues[1].toLongOrNull() ?: continue
            val lineDur = lineMatch.groupValues[2].toLongOrNull() ?: 0L
            val body = lineMatch.groupValues[3]

            val tokens = YRC_TOKEN.findAll(body).toList()
            if (tokens.isEmpty()) continue

            val runs = ArrayList<TimedRun>(tokens.size)
            for (i in tokens.indices) {
                val tok = tokens[i]
                val wStart = tok.groupValues[1].toLongOrNull() ?: continue
                val wDur = tok.groupValues[2].toLongOrNull() ?: 0L
                val textStart = tok.range.last + 1
                val textEnd = if (i + 1 < tokens.size) tokens[i + 1].range.first else body.length
                if (textStart >= textEnd) continue
                val piece = EnhancedLrc.decodeEntities(body.substring(textStart, textEnd))
                if (piece.isEmpty()) continue
                val safeStart = wStart.coerceAtLeast(0L)
                val safeEnd = (safeStart + wDur.coerceAtLeast(0L)).coerceAtLeast(safeStart)
                runs += TimedRun(safeStart, safeEnd, piece)
            }

            val lineText = runs.joinToString("") { it.raw }.trim()
            if (lineText.isEmpty() || PURE_MUSIC_NOTICE.matches(lineText)) continue

            val words = wordsFromRuns(runs)
            val distinctStarts = runs.filter { it.raw.isNotBlank() }.map { it.startMs }.distinct().size
            val sungUntil = (lineStart + lineDur).takeIf { lineDur > 0L }
            parsed += when {
                (words.size == 1 && runs.size == 1 && lineText.length > 4) ||
                    (words.size > 1 && distinctStarts <= 1 && lineText.length > 4) -> {
                    LyricLine(
                        timeMs = lineStart,
                        text = lineText,
                        sungUntilMs = sungUntil,
                    )
                }
                words.isNotEmpty() -> {
                    val startMs = minOf(lineStart, words.first().startMs)
                    val endMs = maxOf(sungUntil ?: 0L, words.last().endMs).takeIf { it > startMs }
                    LyricLine(
                        timeMs = startMs,
                        text = lineText,
                        words = words,
                        sungUntilMs = endMs,
                    )
                }
                else -> LyricLine(timeMs = lineStart, text = lineText, sungUntilMs = sungUntil)
            }
        }
        val cleaned = stripCreditLines(parsed)
        if (cleaned.isEmpty()) return emptyList()
        return cleaned.sortedBy { it.timeMs }.withInstrumentalGaps()
    }

    /**
     * Parses NetEase standard LRC (skipping JSON metadata rows and credit lines).
     */
    internal fun parseLrc(raw: String): List<LyricLine>? {
        val filtered = raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("{") }
            .joinToString("\n")
        if (filtered.isEmpty() || LyricsSanity.isGarbledOrBinary(filtered)) return null
        val parsed = EnhancedLrc.parse(filtered)
            .ifEmpty { LrcLib.parseLrc(filtered) }
            .ifEmpty {
                filtered.lineSequence()
                    .filterNot { it.startsWith("[") && it.endsWith("]") }
                    .map { LyricLine(0L, it) }
                    .toList()
            }
        val withoutPure = parsed.filterNot { PURE_MUSIC_NOTICE.matches(it.text.trim()) }
        val cleaned = stripCreditLines(withoutPure)
        return cleaned.takeIf { it.isNotEmpty() }
    }

    internal fun stripCreditLines(lines: List<LyricLine>): List<LyricLine> {
        if (lines.isEmpty()) return lines
        val headLimit = min(15, lines.lastIndex)
        var headCut = 0
        for (i in 0..headLimit) {
            val txt = lines[i].text.trim()
            if (txt.isEmpty() || CREDIT_LINE.matches(txt)) {
                headCut = i + 1
            } else {
                break
            }
        }
        val afterHead = lines.drop(headCut)
        if (afterHead.isEmpty()) return emptyList()
        val tailLimit = min(10, afterHead.lastIndex)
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

    internal fun scoreAndRank(
        candidates: List<SearchSong>,
        targetTitle: String,
        artistTokens: List<String>,
        durationMs: Long,
        album: String?,
    ): List<ScoredSong> {
        if (candidates.isEmpty()) return emptyList()
        val normTargetFull = targetTitle.normalizeFull()
        val normTargetCore = targetTitle.normalizeCore()
        val romajiTargetCore = TrackMatcher.romajiOf(normTargetCore)
        val targetEditions = TrackMatcher.editionMarkersOf(targetTitle)
        val targetIsCoverOrVariant = COVER_OR_VARIANT_MARKERS.containsMatchIn(targetTitle)
        val normAlbum = album?.normalizeCore().orEmpty()
        val normArtistTokens = artistTokens.map { it.normalizeCore() }.filter { it.isNotEmpty() }

        return candidates.mapNotNull { cand ->
            val candTitleFull = cand.name.normalizeFull()
            val candTitleCore = cand.name.normalizeCore()
            if (candTitleCore.isEmpty()) return@mapNotNull null

            // Reject fan covers / music box / instrumental / DJ uploads when target is not one.
            val candAllNames = cand.name + " " + cand.aliases.joinToString(" ") + " " +
                cand.artists.joinToString(" ") { it.name }
            if (!targetIsCoverOrVariant && COVER_OR_VARIANT_MARKERS.containsMatchIn(candAllNames)) {
                return@mapNotNull null
            }

            // 1. Title check
            val titleExact = candTitleFull == normTargetFull || candTitleCore == normTargetCore
            val titleRomaji = !titleExact && romajiTargetCore.isNotEmpty() &&
                romajiTargetCore == TrackMatcher.romajiOf(candTitleCore)
            val titleContained = !titleExact && !titleRomaji &&
                normTargetCore.length >= 4 && candTitleCore.length >= 4 &&
                (candTitleCore.contains(normTargetCore) || normTargetCore.contains(candTitleCore))
            if (!titleExact && !titleRomaji && !titleContained) return@mapNotNull null

            // 2. Edition / version compatibility
            val candEditions = TrackMatcher.editionMarkersOf(cand.name)
            if (targetEditions != candEditions) return@mapNotNull null

            // 3. Duration check
            val durationDrift = if (durationMs > 0L && cand.durationMs > 0L) {
                abs(cand.durationMs - durationMs)
            } else {
                null
            }
            if (durationDrift != null && durationDrift > DURATION_MAX_DRIFT_MS) {
                return@mapNotNull null
            }

            // 4. Artist / album identity check
            val candArtistNames = cand.artists.flatMap { ar ->
                buildList {
                    if (ar.name.isNotBlank()) add(ar.name)
                    addAll(ar.aliases)
                    addAll(ar.translations)
                }
            }
            val candArtistNorms = candArtistNames
                .flatMap { extractArtistTokens(it) + it }
                .map { it.normalizeCore() }
                .filter { it.isNotEmpty() }
                .distinct()
            val candArtistRomajis = candArtistNorms.map { TrackMatcher.romajiOf(it) }.filter { it.length >= 2 }

            val artistExact = normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                val tr = TrackMatcher.romajiOf(t)
                candArtistNorms.any { it == t } ||
                    (tr.length >= 2 && candArtistRomajis.any { it == tr })
            }
            val artistPartial = !artistExact && normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                t.length >= 2 && candArtistNorms.any { ct -> ct.length >= 2 && (ct.contains(t) || t.contains(ct)) }
            }
            val albumMatches = normAlbum.length >= 3 &&
                cand.album?.name?.normalizeCore()?.let { it.contains(normAlbum) || normAlbum.contains(it) } == true

            val strongIdentity = artistExact || artistPartial || albumMatches ||
                (normArtistTokens.isEmpty() && titleExact) ||
                (titleExact && durationDrift != null && durationDrift <= 3_000L)
            if (!strongIdentity) return@mapNotNull null

            var score = 0
            score += when {
                titleExact -> 80
                titleRomaji -> 65
                else -> 40
            }
            score += when {
                artistExact -> 60
                artistPartial -> 40
                albumMatches -> 35
                else -> 0
            }
            if (durationDrift != null) {
                score += when {
                    durationDrift <= 2_000L -> 45
                    durationDrift <= 5_000L -> 30
                    else -> 10
                }
            }
            if (albumMatches) score += 15
            ScoredSong(cand, score)
        }.sortedByDescending { it.score }
    }

    /**
     * Extracts artist tokens including voice-actor names inside `(CV.xxx)` parentheses
     * so character songs (e.g. `天王寺璃奈 (CV.田中ちえ美)`) match NetEase's voice-actor credits.
     */
    internal fun extractArtistTokens(rawArtist: String): List<String> {
        if (rawArtist.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        val cvRegex = Regex("""(?i)(?:cv|ｃｖ)[.．:\s]+([^)）\]】]+)""")
        for (m in cvRegex.findAll(rawArtist)) {
            val actor = m.groupValues[1].trim()
            if (actor.isNotEmpty()) out += actor
        }
        val base = rawArtist.stripBrackets()
        for (part in base.split(Regex("""[,、&＆/／・×]|\s+(?i)(feat|ft|featuring|with|cv)\.?\s+"""))) {
            val clean = part.trim()
            if (clean.isNotEmpty() && clean.lowercase() !in PLACEHOLDER_ARTISTS) {
                out += clean
            }
        }
        return out.toList()
    }

    private fun syncTierOf(lines: List<LyricLine>): Int = when {
        lines.any { it.isWordSynced } -> SYNC_TIER_WORD
        lines.any { it.timeMs > 0L } -> SYNC_TIER_LINE
        else -> SYNC_TIER_PLAIN
    }

    private const val SYNC_TIER_PLAIN = 0
    private const val SYNC_TIER_LINE = 1
    private const val SYNC_TIER_WORD = 2

    private fun String.nfkc(): String = Normalizer.normalize(this, Normalizer.Form.NFKC)

    private fun String.stripBrackets(): String =
        replace(Regex("""[(（\[【「『].*?[)）\]】」』]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { trim() }

    private fun String.normalizeFull(): String =
        nfkc()
            .lowercase()
            .replace(Regex("""[\s!！?？,、.&＆/／・×~〜\-ー'"`’”♣♠♥♦♪♫★☆]+"""), "")

    private fun String.normalizeCore(): String =
        nfkc()
            .stripBrackets()
            .lowercase()
            .replace(Regex("""[\s!！?？,、.&＆/／・×~〜\-ー'"`’”♣♠♥♦♪♫★☆]+"""), "")

    @Serializable
    internal data class SearchEnvelope(
        val code: Int = 0,
        val result: SearchResult? = null,
    )

    @Serializable
    internal data class SearchResult(
        val songs: List<SearchSong> = emptyList(),
    )

    @Serializable
    internal data class SearchSong(
        val id: Long = 0L,
        val name: String = "",
        @SerialName("ar") val artists: List<SearchArtist> = emptyList(),
        @SerialName("al") val album: SearchAlbum? = null,
        @SerialName("dt") val durationMs: Long = 0L,
        @SerialName("alia") val aliases: List<String> = emptyList(),
    )

    @Serializable
    internal data class SearchArtist(
        val name: String = "",
        @SerialName("alias") val aliases: List<String> = emptyList(),
        @SerialName("tns") val translations: List<String> = emptyList(),
    )

    @Serializable
    internal data class SearchAlbum(
        val name: String = "",
    )

    @Serializable
    private data class LyricEnvelope(
        val code: Int = 0,
        val nolyric: Boolean = false,
        val uncollected: Boolean = false,
        val yrc: LyricPayload? = null,
        val lrc: LyricPayload? = null,
    )

    @Serializable
    private data class LyricPayload(
        val lyric: String = "",
    )

    internal data class ScoredSong(val song: SearchSong, val score: Int)

    private data class DecodedCandidate(
        val scored: ScoredSong,
        val lines: List<LyricLine>,
        val syncTier: Int,
        val lastLineSec: Int?,
    )
}
