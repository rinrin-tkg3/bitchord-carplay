package com.music.bitchord.data.lyrics

import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.text.Normalizer
import java.util.Base64
import java.util.zip.InflaterInputStream
import kotlin.math.abs
import kotlin.math.min

/**
 * Word-synced (`LRCX`) and line-synced lyrics from KuWo Music (酷我音楽).
 *
 * Primary endpoint (`newlyric.kuwo.cn/newlyric.lrc`) returns XOR (`yeelion`) +
 * zlib + Base64 + GB18030 word-level LRCX; falls back to the public web JSON
 * endpoint (`kuwo.cn/openapi/v1/www/lyric/getlyric`).
 */
object KuWoLyrics {

    private const val SEARCH_ENDPOINT = "https://search.kuwo.cn/r.s"
    private const val LRCX_ENDPOINT = "https://newlyric.kuwo.cn/newlyric.lrc"
    private const val WEB_LYRIC_ENDPOINT = "https://kuwo.cn/openapi/v1/www/lyric/getlyric"
    private const val DURATION_TOLERANCE_SECONDS = 8

    private val XOR_KEY = "yeelion".toByteArray(Charsets.US_ASCII)

    private val REQUEST_HEADERS = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
        "Referer" to "https://www.kuwo.cn/",
    )

    private val COVER_OR_VARIANT_MARKERS = Regex(
        """(?i)(翻自|翻唱|cover|オルゴール|music\s*box|八音盒|伴奏|off\s*vocal|instrumental|カラオケ|karaoke|piano\s*ver|ピアノ|guitar\s*ver|remix|dj版|sped\s*up|nightcore|8d|mashup|bootleg)""",
    )

    private val SCALE_RE = Regex("""\[kuwo:(\d+)]""")
    private val OFFSET_RE = Regex("""^\[offset:(-?\d+)]$""", RegexOption.IGNORE_CASE)
    private val TAG_LINE_RE = Regex("""^\[[A-Za-z]+:[^]]*]$""")
    private val TIME_LINE_RE = Regex("""^\[(\d{2}):(\d{2})\.(\d{2,3})](.*)$""")
    private val WORD_RE = Regex("""<(-?\d+),(-?\d+)>([^<]*)""")
    private val HTML_TAG_RE = Regex("""<[^>]*>""")

    private val HEADER_TITLE_ARTIST = Regex("""^.{1,80}\s+-\s+.{1,80}$""")
    private val CREDIT_LINE = Regex(
        """^(?:作[词詞]|填[词詞]|[词詞]\s*曲|[词詞]|作\s*曲|曲|[编編]\s*曲|制作人?|監[制製]|监制|混音|母[带帶]|[录錄]音|演唱|原唱|和声|合声|吉他|贝斯|鼓|键盘|弦乐|出品|发行|企画|企划|统筹|鸣谢|OP|SP|Lyrics?\s*by|Composed?\s*by|Arranged?\s*by|Produced?\s*by|Vocal)\s*[:：/\-].*$""",
        RegexOption.IGNORE_CASE,
    )

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) return@withContext null

        val strippedTitle = cleanTitle.stripBrackets()
        val artistTokens = NetEaseLyrics.extractArtistTokens(cleanArtist)
        val primaryArtist = artistTokens.firstOrNull().orEmpty()
        val secondaryArtist = artistTokens.getOrNull(1)
        val targetSec = (durationMs / 1000L).toInt().takeIf { it > 0 }

        val collected = LinkedHashMap<String, SearchItem>()
        fun collect(query: String) {
            if (query.isBlank()) return
            for (item in searchSongs(query)) {
                val id = extractMusicId(item)
                if (id.isNotEmpty()) collected.putIfAbsent(id, item)
            }
        }

        fun hasStrongCandidate(): Boolean =
            scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, targetSec, album)
                .firstOrNull()?.let { it.score >= 140 } == true

        collect(if (primaryArtist.isNotEmpty()) "$primaryArtist $cleanTitle" else cleanTitle)
        if (!hasStrongCandidate() && !secondaryArtist.isNullOrBlank()) {
            collect("$secondaryArtist $strippedTitle")
        }
        if (!hasStrongCandidate() && strippedTitle != cleanTitle) {
            collect(strippedTitle)
        }

        val ranked = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, targetSec, album)
        if (ranked.isEmpty()) return@withContext null

        var bestFallback: List<LyricLine>? = null
        for (scored in ranked.take(2)) {
            val musicId = extractMusicId(scored.item)
            if (musicId.isEmpty()) continue
            val lines = fetchLyricsForId(musicId) ?: continue
            if (KuGou.isInstrumentalNotice(lines)) continue
            if (!LyricsSanity.isValidLines(lines, durationMs)) continue
            if (lines.any { it.isWordSynced }) return@withContext lines
            if (bestFallback == null) bestFallback = lines
        }
        bestFallback
    }

    internal fun xorYeelion(bytes: ByteArray): ByteArray {
        val out = ByteArray(bytes.size)
        for (i in bytes.indices) {
            out[i] = (bytes[i].toInt() xor XOR_KEY[i % XOR_KEY.size].toInt()).toByte()
        }
        return out
    }

    /**
     * Decrypts KuWo `newlyric.lrc` binary payloads:
     * `"tp=content...\r\n\r\n"` + zlib deflate -> UTF-8 Base64 -> XOR `"yeelion"` -> GB18030.
     */
    internal fun decryptLrcx(raw: ByteArray): String? {
        if (raw.size < 10) return null
        val prefix = raw.copyOfRange(0, 10).toString(Charsets.US_ASCII)
        if (!prefix.equals("tp=content", ignoreCase = true)) return null

        var headerEnd = -1
        for (i in 0..(raw.size - 4)) {
            if (raw[i] == 13.toByte() && raw[i + 1] == 10.toByte() &&
                raw[i + 2] == 13.toByte() && raw[i + 3] == 10.toByte()
            ) {
                headerEnd = i + 4
                break
            }
        }
        if (headerEnd < 0 || headerEnd >= raw.size) return null

        val inflatedBytes = runCatching {
            InflaterInputStream(ByteArrayInputStream(raw, headerEnd, raw.size - headerEnd)).use { it.readBytes() }
        }.getOrNull() ?: return null
        val inflatedStr = inflatedBytes.toString(Charsets.UTF_8).trim()
        if (inflatedStr.isEmpty()) return null

        val payload = runCatching { Base64.getDecoder().decode(inflatedStr) }.getOrNull() ?: return null
        if (payload.isEmpty()) return null

        val plainBytes = xorYeelion(payload)
        val charset = runCatching { Charset.forName("GB18030") }
            .recoverCatching { Charset.forName("GBK") }
            .getOrDefault(Charsets.UTF_8)
        val decoded = plainBytes.toString(charset)
        if (LyricsSanity.isGarbledOrBinary(decoded)) return null
        return decoded
    }

    /**
     * Parses decrypted KuWo LRCX text with `[kuwo:<octal>]` scale factors and
     * `<p1,p2>text` word timing tokens.
     */
    internal fun parseLrcx(text: String): List<LyricLine> {
        val (scale1, scale2) = parseScale(text)
        var fileOffsetMs = 0L
        val rawLines = ArrayList<LyricLine>()

        for (sourceLine in text.lineSequence()) {
            val trimmed = sourceLine.trim()
            if (trimmed.isEmpty()) continue
            val offsetMatch = OFFSET_RE.matchEntire(trimmed)
            if (offsetMatch != null) {
                fileOffsetMs = -(offsetMatch.groupValues[1].toLongOrNull() ?: 0L)
                continue
            }
            if (TAG_LINE_RE.matches(trimmed)) continue

            val lineMatch = TIME_LINE_RE.matchEntire(trimmed) ?: continue
            val mm = lineMatch.groupValues[1].toLongOrNull() ?: continue
            val ss = lineMatch.groupValues[2].toLongOrNull() ?: continue
            val fracStr = lineMatch.groupValues[3]
            val millis = if (fracStr.length == 2) {
                (fracStr.toLongOrNull() ?: 0L) * 10L
            } else {
                fracStr.toLongOrNull() ?: 0L
            }
            val lineStartRaw = mm * 60_000L + ss * 1_000L + millis
            val content = lineMatch.groupValues[4]

            val plain = HTML_TAG_RE.replace(content, "").trim()
            if (plain.isEmpty()) continue

            val wordMatches = WORD_RE.findAll(content).toList()
            if (wordMatches.isNotEmpty()) {
                val allZeroTokens = wordMatches.all {
                    it.groupValues[1].toLongOrNull() == 0L && it.groupValues[2].toLongOrNull() == 0L
                }
                if (allZeroTokens) continue

                val runs = ArrayList<TimedRun>(wordMatches.size)
                for (wm in wordMatches) {
                    val p1 = wm.groupValues[1].toLongOrNull() ?: continue
                    val p2 = wm.groupValues[2].toLongOrNull() ?: continue
                    val wText = EnhancedLrc.decodeEntities(wm.groupValues[3])
                    if (wText.isEmpty()) continue
                    val wordOffsetMs = abs((p1 + p2) / (scale1 * 2L))
                    val durMs = abs((p1 - p2) / (scale2 * 2L)).coerceAtLeast(80L)
                    val wordStartMs = (lineStartRaw + wordOffsetMs + fileOffsetMs).coerceAtLeast(0L)
                    val wordEndMs = wordStartMs + durMs
                    runs += TimedRun(wordStartMs, wordEndMs, wText)
                }

                val lineStartShifted = (lineStartRaw + fileOffsetMs).coerceAtLeast(0L)
                val words = wordsFromRuns(runs)
                if (words.isNotEmpty()) {
                    val startMs = minOf(lineStartShifted, words.first().startMs)
                    val endMs = words.last().endMs.takeIf { it > startMs }
                    rawLines += LyricLine(
                        timeMs = startMs,
                        text = plain,
                        words = words,
                        sungUntilMs = endMs,
                    )
                    continue
                }
            }

            rawLines += LyricLine(
                timeMs = (lineStartRaw + fileOffsetMs).coerceAtLeast(0L),
                text = plain,
            )
        }

        val sorted = rawLines.sortedBy { it.timeMs }
        val seen = HashSet<String>(sorted.size)
        val deduped = sorted.filter { seen.add("${it.timeMs}|${it.text}") }
        val cleaned = stripCreditLines(deduped)
        if (cleaned.isEmpty() || KuGou.isInstrumentalNotice(cleaned)) return emptyList()
        return cleaned.withInstrumentalGaps()
    }

    /**
     * Parses KuWo web fallback JSON (`kuwo.cn/openapi/v1/www/lyric/getlyric`).
     */
    internal fun parseWebLrcList(body: String): List<LyricLine>? {
        val parsed = runCatching { lyricsJson.decodeFromString<WebLyricEnvelope>(body) }.getOrNull()
            ?: return null
        if (parsed.code != 200) return null
        val list = parsed.data?.lrclist.orEmpty()
        if (list.isEmpty()) return null

        val rawLines = list.mapNotNull { item ->
            val timeSec = item.time?.contentOrNull?.toDoubleOrNull() ?: return@mapNotNull null
            if (!timeSec.isFinite() || timeSec < 0.0) return@mapNotNull null
            val text = EnhancedLrc.decodeEntities(HTML_TAG_RE.replace(item.lineLyric, "")).trim()
            if (text.isEmpty()) return@mapNotNull null
            LyricLine(
                timeMs = (timeSec * 1000.0).toLong(),
                text = text,
            )
        }.sortedBy { it.timeMs }

        val cleaned = stripCreditLines(rawLines)
        if (cleaned.isEmpty() || KuGou.isInstrumentalNotice(cleaned)) return null
        return cleaned.withInstrumentalGaps()
    }

    internal fun scoreAndRank(
        candidates: List<SearchItem>,
        targetTitle: String,
        artistTokens: List<String>,
        targetDurationSec: Int?,
        album: String?,
    ): List<ScoredItem> {
        if (candidates.isEmpty()) return emptyList()
        val normTargetCore = targetTitle.normalizeCore()
        if (normTargetCore.isEmpty()) return emptyList()
        val romajiTargetCore = TrackMatcher.romajiOf(normTargetCore)
        val targetIsCoverOrVariant = COVER_OR_VARIANT_MARKERS.containsMatchIn(targetTitle)
        val normAlbum = album?.normalizeCore().orEmpty()
        val normArtistTokens = artistTokens.map { it.normalizeCore() }.filter { it.isNotEmpty() }

        return candidates.mapNotNull { item ->
            val candTitle = unescapeEntities(item.songName.ifBlank { item.name })
            val candArtist = unescapeEntities(item.artist)
            val candAlbum = unescapeEntities(item.album)
            val candCore = candTitle.normalizeCore()
            if (candCore.isEmpty()) return@mapNotNull null

            if (!targetIsCoverOrVariant && COVER_OR_VARIANT_MARKERS.containsMatchIn("$candTitle $candArtist")) {
                return@mapNotNull null
            }

            val titleExact = candCore == normTargetCore
            val titleRomaji = !titleExact && romajiTargetCore.isNotEmpty() &&
                romajiTargetCore == TrackMatcher.romajiOf(candCore)
            val titleContained = !titleExact && !titleRomaji &&
                normTargetCore.length >= 4 && candCore.length >= 4 &&
                (candCore.contains(normTargetCore) || normTargetCore.contains(candCore))
            if (!titleExact && !titleRomaji && !titleContained) return@mapNotNull null

            if (!TrackMatcher.areEditionsCompatible(targetTitle, candTitle)) return@mapNotNull null

            val candDurSec = item.duration?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }
                ?.takeIf { it > 0 }
            val drift = if (targetDurationSec != null && candDurSec != null) {
                abs(candDurSec - targetDurationSec)
            } else {
                null
            }
            if (drift != null && drift > DURATION_TOLERANCE_SECONDS) return@mapNotNull null

            val candArtistTokens = (NetEaseLyrics.extractArtistTokens(candArtist) + candArtist)
                .map { it.normalizeCore() }
                .filter { it.isNotEmpty() }
                .distinct()
            val candArtistRomajis = candArtistTokens.map { TrackMatcher.romajiOf(it) }.filter { it.length >= 2 }

            val artistExact = normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                val tr = TrackMatcher.romajiOf(t)
                candArtistTokens.any { it == t } ||
                    (tr.length >= 2 && candArtistRomajis.any { it == tr }) ||
                    TrackMatcher.sharesArtist(t, candArtist)
            }
            val artistPartial = !artistExact && normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                t.length >= 2 && candArtistTokens.any { ct -> ct.length >= 2 && (ct.contains(t) || t.contains(ct)) }
            }
            val albumMatches = normAlbum.length >= 3 && candAlbum.normalizeCore().let {
                it.length >= 3 && (it.contains(normAlbum) || normAlbum.contains(it))
            }

            val hasIdentity = artistExact || artistPartial || albumMatches ||
                (normArtistTokens.isEmpty() && titleExact) ||
                (titleExact && drift != null && drift <= 3)
            if (!hasIdentity) return@mapNotNull null

            var score = when {
                titleExact -> 80
                titleRomaji -> 65
                else -> 40
            }
            score += when {
                artistExact -> 60
                artistPartial -> 35
                albumMatches -> 30
                else -> 0
            }
            if (drift != null) {
                score += (DURATION_TOLERANCE_SECONDS - drift) * 5
            }
            if (albumMatches) score += 15
            ScoredItem(item, score)
        }.sortedByDescending { it.score }
    }

    private fun parseScale(text: String): Pair<Long, Long> {
        val match = SCALE_RE.find(text) ?: return 1L to 1L
        val octalVal = match.groupValues[1].toLongOrNull(8) ?: return 1L to 1L
        val first = octalVal / 10L
        val second = octalVal % 10L
        return if (first == 0L || second == 0L) 1L to 1L else first to second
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

    private fun searchSongs(query: String): List<SearchItem> {
        val url = SEARCH_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("all", query)
            .addQueryParameter("ft", "music")
            .addQueryParameter("rformat", "json")
            .addQueryParameter("encoding", "utf8")
            .addQueryParameter("pcjson", "1")
            .addQueryParameter("rn", "15")
            .addQueryParameter("pn", "0")
            .build()
        val body = lyricsGet(url.toString(), headers = REQUEST_HEADERS) ?: return emptyList()
        val parsed = runCatching { lyricsJson.decodeFromString<SearchEnvelope>(body) }.getOrNull()
            ?: return emptyList()
        return parsed.abslist
    }

    private fun fetchLyricsForId(musicId: String): List<LyricLine>? {
        val params = "user=12345,web,web,web&requester=localhost&req=1&rid=MUSIC_$musicId&lrcx=1"
        val encodedParams = Base64.getEncoder().encodeToString(xorYeelion(params.toByteArray(Charsets.UTF_8)))
        val lrcxUrl = "$LRCX_ENDPOINT?$encodedParams"
        val rawBytes = lyricsGetBytes(lrcxUrl, headers = REQUEST_HEADERS)
        if (rawBytes != null) {
            val decrypted = decryptLrcx(rawBytes)
            if (!decrypted.isNullOrBlank()) {
                val parsed = parseLrcx(decrypted)
                if (parsed.isNotEmpty()) return parsed
            }
        }

        val webUrl = WEB_LYRIC_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("musicId", musicId)
            .build()
        val webBody = lyricsGet(webUrl.toString(), headers = REQUEST_HEADERS) ?: return null
        return parseWebLrcList(webBody)
    }

    private fun extractMusicId(item: SearchItem): String {
        val raw = item.dcTargetId.ifBlank { item.musicRid }
        return raw.filter(Char::isDigit)
    }

    internal fun unescapeEntities(text: String): String =
        text.replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .trim()

    private fun String.stripBrackets(): String =
        replace(Regex("""[(（\[【「『].*?[)）\]】」』]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { trim() }

    private fun String.normalizeCore(): String =
        Normalizer.normalize(unescapeEntities(this), Normalizer.Form.NFKC)
            .replace(Regex("""[(（\[【「『].*?[)）\]】」』]"""), " ")
            .lowercase()
            .replace(Regex("""[\s!！?？,、.&＆/／・×~〜\-ー'"`’”♣♠♥♦♪♫★☆]+"""), "")

    @Serializable
    private data class SearchEnvelope(
        val abslist: List<SearchItem> = emptyList(),
    )

    @Serializable
    internal data class SearchItem(
        @SerialName("DC_TARGETID") val dcTargetId: String = "",
        @SerialName("MUSICRID") val musicRid: String = "",
        @SerialName("SONGNAME") val songName: String = "",
        @SerialName("NAME") val name: String = "",
        @SerialName("ARTIST") val artist: String = "",
        @SerialName("ALBUM") val album: String = "",
        @SerialName("DURATION") val duration: JsonPrimitive? = null,
    )

    @Serializable
    private data class WebLyricEnvelope(
        val code: Int = 0,
        val data: WebLyricData? = null,
    )

    @Serializable
    private data class WebLyricData(
        val lrclist: List<WebLyricItem> = emptyList(),
    )

    @Serializable
    private data class WebLyricItem(
        val time: JsonPrimitive? = null,
        val lineLyric: String = "",
    )

    internal data class ScoredItem(val item: SearchItem, val score: Int)
}
