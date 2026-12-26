package com.music.bitchord.data.lyrics

import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.text.Normalizer

/**
 * Syllable- and word-synced TTML lyrics from AMLL-TTML-DB (`api.amll.dev`).
 *
 * Strictly verifies title, edition compatibility, cover exclusions, and ISRC /
 * artist / album identity before fetching and parsing the TTML payload through
 * [TtmlLyrics.parse].
 */
object AmllLyrics {

    private const val SEARCH_ENDPOINT = "https://api.amll.dev/v1/lyrics/search"
    private const val GET_ENDPOINT = "https://api.amll.dev/v1/lyrics/get"

    private val COVER_OR_VARIANT_MARKERS = Regex(
        """(?i)(翻自|翻唱|cover|オルゴール|music\s*box|八音盒|伴奏|off\s*vocal|instrumental|カラオケ|karaoke|piano\s*ver|ピアノ|guitar\s*ver|remix|dj版|sped\s*up|nightcore|8d|mashup)""",
    )

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        isrc: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) return@withContext null

        val strippedTitle = cleanTitle.stripBrackets()
        val artistTokens = NetEaseLyrics.extractArtistTokens(cleanArtist)
        val primaryArtist = artistTokens.firstOrNull().orEmpty()
        val secondaryArtist = artistTokens.getOrNull(1)

        val collected = LinkedHashMap<Long, SearchItem>()
        fun collect(musicName: String, artistName: String?) {
            if (musicName.isBlank()) return
            for (item in search(musicName, artistName)) {
                if (item.id > 0L) collected.putIfAbsent(item.id, item)
            }
        }

        fun hasStrongCandidate(): Boolean =
            scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, album, isrc)
                .firstOrNull()?.let { it.score >= 130 } == true

        collect(cleanTitle, primaryArtist.takeIf { it.isNotEmpty() })
        if (!hasStrongCandidate() && !secondaryArtist.isNullOrBlank()) {
            collect(strippedTitle, secondaryArtist)
        }
        if (!hasStrongCandidate() && strippedTitle != cleanTitle) {
            collect(strippedTitle, primaryArtist.takeIf { it.isNotEmpty() })
        }
        if (!hasStrongCandidate()) {
            collect(strippedTitle, null)
        }

        val ranked = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, album, isrc)
        if (ranked.isEmpty()) return@withContext null

        var bestFallback: List<LyricLine>? = null
        for (scored in ranked.take(2)) {
            val ttml = fetchTtml(scored.item.id) ?: continue
            val lines = TtmlLyrics.parse(ttml)
            if (lines.isEmpty() || !LyricsSanity.isValidLines(lines, durationMs)) continue
            if (lines.any { it.isWordSynced }) return@withContext lines
            if (bestFallback == null) bestFallback = lines
        }
        bestFallback
    }

    internal fun scoreAndRank(
        candidates: List<SearchItem>,
        targetTitle: String,
        artistTokens: List<String>,
        album: String?,
        targetIsrc: String?,
    ): List<ScoredItem> {
        if (candidates.isEmpty()) return emptyList()
        val normTargetCore = targetTitle.normalizeCore()
        if (normTargetCore.isEmpty()) return emptyList()
        val romajiTargetCore = TrackMatcher.romajiOf(normTargetCore)
        val targetIsCoverOrVariant = COVER_OR_VARIANT_MARKERS.containsMatchIn(targetTitle)
        val normAlbum = album?.normalizeCore().orEmpty()
        val normArtistTokens = artistTokens.map { it.normalizeCore() }.filter { it.isNotEmpty() }
        val cleanIsrc = targetIsrc?.trim()?.uppercase().orEmpty()

        return candidates.mapNotNull { item ->
            val musicNames = item.musicNames.filter { it.isNotBlank() }
            if (musicNames.isEmpty()) return@mapNotNull null

            val allNamesForCoverCheck = (musicNames + item.artistNames).joinToString(" ")
            if (!targetIsCoverOrVariant && COVER_OR_VARIANT_MARKERS.containsMatchIn(allNamesForCoverCheck)) {
                return@mapNotNull null
            }

            val isrcExact = cleanIsrc.isNotEmpty() &&
                item.isrcs.any { it.trim().equals(cleanIsrc, ignoreCase = true) }

            var titleExact = false
            var titleRomaji = false
            var titleContained = false
            var editionCompatible = false
            for (candTitle in musicNames) {
                val candCore = candTitle.normalizeCore()
                if (candCore.isEmpty()) continue
                val compat = TrackMatcher.areEditionsCompatible(targetTitle, candTitle)
                val exact = candCore == normTargetCore
                val romaji = !exact && romajiTargetCore.isNotEmpty() &&
                    romajiTargetCore == TrackMatcher.romajiOf(candCore)
                val contained = !exact && !romaji &&
                    normTargetCore.length >= 4 && candCore.length >= 4 &&
                    (candCore.contains(normTargetCore) || normTargetCore.contains(candCore))
                if ((exact || romaji || contained) && compat) {
                    editionCompatible = true
                    if (exact) titleExact = true
                    else if (romaji) titleRomaji = true
                    else if (contained) titleContained = true
                }
            }
            if (!isrcExact && (!editionCompatible || (!titleExact && !titleRomaji && !titleContained))) {
                return@mapNotNull null
            }

            val candArtistRaw = item.artistNames.filter { it.isNotBlank() }
            val candArtistNorms = candArtistRaw
                .flatMap { NetEaseLyrics.extractArtistTokens(it) + it }
                .map { it.normalizeCore() }
                .filter { it.isNotEmpty() }
                .distinct()
            val candArtistRomajis = candArtistNorms.map { TrackMatcher.romajiOf(it) }.filter { it.length >= 2 }

            val artistExact = normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                val tr = TrackMatcher.romajiOf(t)
                candArtistNorms.any { it == t } ||
                    (tr.length >= 2 && candArtistRomajis.any { it == tr }) ||
                    candArtistRaw.any { raw -> TrackMatcher.sharesArtist(t, raw) }
            }
            val artistPartial = !artistExact && normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                t.length >= 2 && candArtistNorms.any { ct -> ct.length >= 2 && (ct.contains(t) || t.contains(ct)) }
            }
            val albumMatches = normAlbum.length >= 3 && item.albumNames.any { candAlb ->
                val ca = candAlb.normalizeCore()
                ca.length >= 3 && (ca.contains(normAlbum) || normAlbum.contains(ca))
            }

            val hasIdentity = isrcExact || artistExact || artistPartial || albumMatches ||
                (normArtistTokens.isEmpty() && titleExact)
            if (!hasIdentity) return@mapNotNull null

            var score = 0
            if (isrcExact) score += 120
            score += when {
                titleExact -> 80
                titleRomaji -> 65
                titleContained -> 40
                else -> 0
            }
            score += when {
                artistExact -> 60
                artistPartial -> 35
                albumMatches -> 30
                else -> 0
            }
            if (albumMatches) score += 15
            ScoredItem(item, score)
        }.sortedByDescending { it.score }
    }

    private fun search(musicName: String, artistName: String?): List<SearchItem> {
        val builder = SEARCH_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("musicName", musicName)
        if (!artistName.isNullOrBlank()) {
            builder.addQueryParameter("artistName", artistName)
        }
        val body = lyricsGet(builder.build().toString()) ?: return emptyList()
        val parsed = runCatching { lyricsJson.decodeFromString<SearchEnvelope>(body) }.getOrNull()
            ?: return emptyList()
        if (parsed.status != 200) return emptyList()
        return parsed.data?.items.orEmpty()
    }

    private fun fetchTtml(id: Long): String? {
        val url = GET_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("id", id.toString())
            .addQueryParameter("format", "ttml")
            .build()
        val body = lyricsGet(url.toString()) ?: return null
        val parsed = runCatching { lyricsJson.decodeFromString<GetEnvelope>(body) }.getOrNull()
            ?: return null
        if (parsed.status != 200) return null
        return parsed.data?.lyrics?.takeIf { it.isNotBlank() }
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
    internal data class SearchEnvelope(
        val status: Int = 0,
        val data: SearchData? = null,
    )

    @Serializable
    internal data class SearchData(
        val items: List<SearchItem> = emptyList(),
    )

    @Serializable
    internal data class SearchItem(
        val id: Long = 0L,
        val musicNames: List<String> = emptyList(),
        val artistNames: List<String> = emptyList(),
        val albumNames: List<String> = emptyList(),
        val isrcs: List<String> = emptyList(),
    )

    @Serializable
    private data class GetEnvelope(
        val status: Int = 0,
        val data: GetData? = null,
    )

    @Serializable
    private data class GetData(
        val lyrics: String = "",
    )

    internal data class ScoredItem(val item: SearchItem, val score: Int)
}
