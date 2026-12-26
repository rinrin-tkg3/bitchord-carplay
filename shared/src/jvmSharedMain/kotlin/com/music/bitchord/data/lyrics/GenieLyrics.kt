package com.music.bitchord.data.lyrics

import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.min

/**
 * Line-synced lyrics from Genie Music (`app.genie.co.kr` + `dn.genie.co.kr`),
 * covering Korean, Japanese, and global releases.
 *
 * Note: Genie's search API wraps `song_name`, `artist_name`, `album_name` in
 * `{"original": "...", "full": "..."}` objects and `duration` in `{"text": "...", "time": sec}`.
 */
object GenieLyrics {

    private const val SEARCH_ENDPOINT = "https://app.genie.co.kr/search/category/songs.json"
    private const val MSL_ENDPOINT = "https://dn.genie.co.kr/app/purchase/get_msl.asp"
    private const val DURATION_TOLERANCE_SECONDS = 8

    private val COVER_OR_VARIANT_MARKERS = Regex(
        """(?i)(翻自|翻唱|cover|オルゴール|music\s*box|八音盒|伴奏|off\s*vocal|instrumental|カラオケ|karaoke|piano\s*ver|ピアノ|guitar\s*ver|remix|dj版|sped\s*up|nightcore|8d|mashup)""",
    )

    private val JSONP_WRAPPER = Regex("""^[^(]*\(([\s\S]*)\)\s*;?\s*$""")
    private val CREDIT_LINE = Regex(
        """^(?:作[词詞]|填[词詞]|[词詞]\s*曲|作\s*曲|[编編]\s*曲|制作人?|監[制製]|监制|混音|母[带帶]|[录錄]音|演唱|原唱|작사|작곡|편곡|Lyrics?\s*by|Composed?\s*by|Arranged?\s*by|Produced?\s*by|Vocal)\s*[:：/\-].*$""",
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
                val id = item.songId.trim()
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

        for (scored in ranked.take(2)) {
            val url = MSL_ENDPOINT.toHttpUrl().newBuilder()
                .addQueryParameter("songid", scored.item.songId)
                .addQueryParameter("callback", "cb")
                .build()
            val body = lyricsGet(url.toString()) ?: continue
            val lines = parseMslJsonp(
                raw = body,
                targetTitle = scored.item.songName?.original.orEmpty().ifBlank { cleanTitle },
                targetArtist = scored.item.artistName?.original.orEmpty().ifBlank { cleanArtist },
            ) ?: continue
            if (!LyricsSanity.isValidLines(lines, durationMs)) continue
            return@withContext lines
        }
        null
    }

    /**
     * Unwraps Genie's JSONP (`cb({"100":"lyric line",...})`) into sorted [LyricLine]s.
     *
     * Does NOT blindly drop lines at low timestamps (real lyrics frequently begin at 100ms).
     * Only leading credit lines or exact title/artist header rows are stripped.
     */
    internal fun parseMslJsonp(
        raw: String,
        targetTitle: String = "",
        targetArtist: String = "",
    ): List<LyricLine>? {
        val trimmed = raw.trim()
        val jsonText = JSONP_WRAPPER.matchEntire(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed
        if (!jsonText.startsWith("{")) return null

        val obj = runCatching { lyricsJson.decodeFromString<JsonObject>(jsonText) }.getOrNull()
            ?: return null
        val parsed = obj.entries.mapNotNull { (key, value) ->
            val timeMs = key.trim().toLongOrNull() ?: return@mapNotNull null
            if (timeMs < 0L) return@mapNotNull null
            val text = EnhancedLrc.decodeEntities(
                runCatching { value.jsonPrimitive.content }.getOrDefault(""),
            ).trim()
            if (text.isEmpty()) return@mapNotNull null
            LyricLine(timeMs = timeMs, text = text)
        }.sortedBy { it.timeMs }

        if (parsed.isEmpty()) return null
        val cleaned = stripLeadingHeaders(parsed, targetTitle, targetArtist)
        if (cleaned.isEmpty()) return null
        val joined = cleaned.joinToString("\n") { it.text }
        if (LyricsSanity.isGarbledOrBinary(joined)) return null
        return cleaned.withInstrumentalGaps()
    }

    private fun stripLeadingHeaders(
        lines: List<LyricLine>,
        targetTitle: String,
        targetArtist: String,
    ): List<LyricLine> {
        val normTitle = targetTitle.normalizeCore()
        val normArtist = targetArtist.normalizeCore()
        val limit = min(5, lines.lastIndex)
        var cut = 0
        for (i in 0..limit) {
            val txt = lines[i].text.trim()
            val normLine = txt.normalizeCore()
            val isCredit = CREDIT_LINE.matches(txt)
            val isTitleArtistHeader = lines.size > 3 && normTitle.isNotEmpty() && (
                (normLine == normTitle && i == 0 && lines[i].timeMs == 0L) ||
                    (normArtist.isNotEmpty() && normLine == normTitle + normArtist) ||
                    (normArtist.isNotEmpty() && normLine == normArtist + normTitle)
                )
            if (txt.isEmpty() || isCredit || isTitleArtistHeader) {
                cut = i + 1
            } else {
                break
            }
        }
        return lines.drop(cut)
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
            val candTitle = item.songName?.original.orEmpty().ifBlank { item.songName?.full.orEmpty() }
            val candArtist = item.artistName?.original.orEmpty().ifBlank { item.artistName?.full.orEmpty() }
            val candAlbum = item.albumName?.original.orEmpty().ifBlank { item.albumName?.full.orEmpty() }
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

            if (!TrackMatcher.areEditionsCompatible(targetTitle, candTitle)) {
                return@mapNotNull null
            }

            val candDurSec = item.duration?.time?.takeIf { it > 0 }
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

    private fun searchSongs(query: String): List<SearchItem> {
        val url = SEARCH_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("pagesize", "10")
            .build()
        val body = lyricsGet(url.toString()) ?: return emptyList()
        val parsed = runCatching { lyricsJson.decodeFromString<SearchEnvelope>(body) }.getOrNull()
            ?: return emptyList()
        return parsed.searchResult?.result?.songs?.items.orEmpty()
    }

    private fun String.stripBrackets(): String =
        replace(Regex("""[(（\[【「『].*?[)）\]】」』]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { trim() }

    private fun String.normalizeCore(): String =
        Normalizer.normalize(this, Normalizer.Form.NFKC)
            .replace(Regex("""[(（\[【「『].*?[)）\]】」』]"""), " ")
            .lowercase()
            .replace(Regex("""[\s!！?？,、.&＆/／・×~〜\-ー'"`’”♣♠♥♦♪♫★☆]+"""), "")

    @Serializable
    private data class SearchEnvelope(
        val searchResult: SearchResultNode? = null,
    )

    @Serializable
    private data class SearchResultNode(
        val result: ResultNode? = null,
    )

    @Serializable
    private data class ResultNode(
        val songs: SongsNode? = null,
    )

    @Serializable
    private data class SongsNode(
        val items: List<SearchItem> = emptyList(),
    )

    @Serializable
    internal data class SearchItem(
        @SerialName("song_id") val songId: String = "",
        @SerialName("song_name") val songName: LocalizedText? = null,
        @SerialName("artist_name") val artistName: LocalizedText? = null,
        @SerialName("album_name") val albumName: LocalizedText? = null,
        val duration: DurationNode? = null,
    )

    @Serializable
    internal data class LocalizedText(
        val original: String = "",
        val full: String = "",
    )

    @Serializable
    internal data class DurationNode(
        val text: String = "",
        val time: Int = 0,
    )

    internal data class ScoredItem(val item: SearchItem, val score: Int)
}
