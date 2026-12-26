package com.music.bitchord.data.lyrics

import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.text.Normalizer
import kotlin.math.abs

/**
 * Syllable- and line-synced TTML lyrics from RMM Revival (`lyrics.rmmreviv.al`),
 * keyed by Apple/iTunes track ID.
 *
 * Searches iTunes Search (`country=JP` first, then `country=US` fallback) with
 * strict title/edition/cover/artist/duration matching before requesting RMM Revival.
 */
object RmmRevivalLyrics {

    private const val ITUNES_SEARCH_ENDPOINT = "https://itunes.apple.com/search"
    private const val RMM_LYRICS_ENDPOINT = "https://lyrics.rmmreviv.al/lyrics"
    private const val DURATION_MAX_DRIFT_MS = 10_000L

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

        val collected = LinkedHashMap<Long, ItunesTrack>()
        fun collect(term: String, country: String) {
            if (term.isBlank()) return
            for (track in searchItunes(term, country)) {
                if (track.trackId > 0L) collected.putIfAbsent(track.trackId, track)
            }
        }

        fun hasStrongCandidate(): Boolean =
            scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
                .firstOrNull()?.let { it.score >= 145 } == true

        val primaryQuery = if (primaryArtist.isNotEmpty()) "$cleanTitle $primaryArtist" else cleanTitle
        collect(primaryQuery, "JP")
        if (!hasStrongCandidate() && !secondaryArtist.isNullOrBlank()) {
            collect("$strippedTitle $secondaryArtist", "JP")
        }
        if (!hasStrongCandidate()) {
            collect(primaryQuery, "US")
        }
        if (!hasStrongCandidate() && strippedTitle != cleanTitle) {
            collect(if (primaryArtist.isNotEmpty()) "$strippedTitle $primaryArtist" else strippedTitle, "JP")
        }

        val ranked = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
        if (ranked.isEmpty()) return@withContext null

        val cleanTargetIsrc = isrc?.trim().orEmpty()
        var bestTier = -1
        var bestLines: List<LyricLine>? = null

        for (scored in ranked.take(2)) {
            val url = RMM_LYRICS_ENDPOINT.toHttpUrl().newBuilder()
                .addQueryParameter("id", scored.track.trackId.toString())
                .build()
            val body = lyricsGet(url.toString()) ?: continue
            val envelope = runCatching { lyricsJson.decodeFromString<RmmEnvelope>(body) }.getOrNull()
                ?: continue
            if (!envelope.hasLyrics) continue

            val payloadIsrc = envelope.isrc?.trim().orEmpty()
            if (cleanTargetIsrc.isNotEmpty() && payloadIsrc.isNotEmpty() &&
                !cleanTargetIsrc.equals(payloadIsrc, ignoreCase = true)
            ) {
                continue
            }

            val lines = parseEnvelope(envelope) ?: continue
            if (!LyricsSanity.isValidLines(lines, durationMs)) continue
            val tier = syncTierOf(lines)
            if (tier > bestTier) {
                bestTier = tier
                bestLines = lines
            }
            if (tier == SYNC_TIER_WORD && scored.score >= 145) {
                return@withContext lines
            }
        }
        bestLines
    }

    internal fun parsePayload(body: String): List<LyricLine>? {
        val envelope = runCatching { lyricsJson.decodeFromString<RmmEnvelope>(body) }.getOrNull()
            ?: return null
        if (!envelope.hasLyrics) return null
        return parseEnvelope(envelope)
    }

    private fun parseEnvelope(envelope: RmmEnvelope): List<LyricLine>? {
        val ttml = envelope.ttml?.takeIf { it.isNotBlank() }
        if (ttml != null) {
            val parsed = TtmlLyrics.parse(ttml)
            if (parsed.isNotEmpty()) return parsed
        }

        val synced = envelope.syncedLyrics?.takeIf { it.isNotBlank() }
        if (synced != null && !LyricsSanity.isGarbledOrBinary(synced)) {
            val parsed = EnhancedLrc.parse(synced).ifEmpty { LrcLib.parseLrc(synced) }
            if (parsed.isNotEmpty()) return parsed
        }

        val lineLyrics = envelope.lineLyrics.orEmpty()
        if (lineLyrics.isNotEmpty()) {
            val parsed = lineLyrics.mapNotNull { entry ->
                val text = entry.text.trim()
                val timeSec = entry.time ?: return@mapNotNull null
                if (text.isEmpty() || !timeSec.isFinite() || timeSec < 0.0) return@mapNotNull null
                LyricLine(
                    timeMs = (timeSec * 1000.0).toLong(),
                    text = text,
                )
            }.sortedBy { it.timeMs }
            if (parsed.isNotEmpty()) return parsed.withInstrumentalGaps()
        }

        val plain = envelope.plainLyrics?.takeIf { it.isNotBlank() }
        if (plain != null && !LyricsSanity.isGarbledOrBinary(plain)) {
            val lines = plain.lineSequence()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .map { LyricLine(0L, it) }
                .toList()
            if (lines.isNotEmpty()) return lines
        }

        return null
    }

    internal fun scoreAndRank(
        candidates: List<ItunesTrack>,
        targetTitle: String,
        artistTokens: List<String>,
        durationMs: Long,
        album: String?,
    ): List<ScoredTrack> {
        if (candidates.isEmpty()) return emptyList()
        val normTargetCore = targetTitle.normalizeCore()
        if (normTargetCore.isEmpty()) return emptyList()
        val romajiTargetCore = TrackMatcher.romajiOf(normTargetCore)
        val targetIsCoverOrVariant = COVER_OR_VARIANT_MARKERS.containsMatchIn(targetTitle)
        val normAlbum = album?.normalizeCore().orEmpty()
        val normArtistTokens = artistTokens.map { it.normalizeCore() }.filter { it.isNotEmpty() }

        return candidates.mapNotNull { track ->
            val candCore = track.trackName.normalizeCore()
            if (candCore.isEmpty()) return@mapNotNull null

            if (!targetIsCoverOrVariant &&
                COVER_OR_VARIANT_MARKERS.containsMatchIn("${track.trackName} ${track.artistName}")
            ) {
                return@mapNotNull null
            }

            val titleExact = candCore == normTargetCore
            val titleRomaji = !titleExact && romajiTargetCore.isNotEmpty() &&
                romajiTargetCore == TrackMatcher.romajiOf(candCore)
            val titleContained = !titleExact && !titleRomaji &&
                normTargetCore.length >= 4 && candCore.length >= 4 &&
                (candCore.contains(normTargetCore) || normTargetCore.contains(candCore))
            if (!titleExact && !titleRomaji && !titleContained) return@mapNotNull null

            if (!TrackMatcher.areEditionsCompatible(targetTitle, track.trackName)) {
                return@mapNotNull null
            }

            val drift = if (durationMs > 0L && track.trackTimeMillis > 0L) {
                abs(track.trackTimeMillis - durationMs)
            } else {
                null
            }
            if (drift != null && drift > DURATION_MAX_DRIFT_MS) return@mapNotNull null

            val candArtistTokens = (NetEaseLyrics.extractArtistTokens(track.artistName) + track.artistName)
                .map { it.normalizeCore() }
                .filter { it.isNotEmpty() }
                .distinct()
            val candArtistRomajis = candArtistTokens.map { TrackMatcher.romajiOf(it) }.filter { it.length >= 2 }

            val artistExact = normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                val tr = TrackMatcher.romajiOf(t)
                candArtistTokens.any { it == t } ||
                    (tr.length >= 2 && candArtistRomajis.any { it == tr }) ||
                    TrackMatcher.sharesArtist(t, track.artistName)
            }
            val artistPartial = !artistExact && normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                t.length >= 2 && candArtistTokens.any { ct -> ct.length >= 2 && (ct.contains(t) || t.contains(ct)) }
            }
            val albumMatches = normAlbum.length >= 3 && track.collectionName.normalizeCore().let {
                it.length >= 3 && (it.contains(normAlbum) || normAlbum.contains(it))
            }

            val hasIdentity = artistExact || artistPartial || albumMatches ||
                (normArtistTokens.isEmpty() && titleExact) ||
                (titleExact && drift != null && drift <= 3_000L)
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
                score += when {
                    drift <= 2_000L -> 45
                    drift <= 5_000L -> 30
                    else -> 10
                }
            }
            if (albumMatches) score += 15
            ScoredTrack(track, score)
        }.sortedByDescending { it.score }
    }

    private fun searchItunes(term: String, country: String): List<ItunesTrack> {
        val url = ITUNES_SEARCH_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("term", term)
            .addQueryParameter("entity", "song")
            .addQueryParameter("limit", "10")
            .addQueryParameter("country", country)
            .build()
        val body = lyricsGet(url.toString()) ?: return emptyList()
        val parsed = runCatching { lyricsJson.decodeFromString<ItunesSearchResponse>(body) }.getOrNull()
            ?: return emptyList()
        return parsed.results
    }

    private fun syncTierOf(lines: List<LyricLine>): Int = when {
        lines.any { it.isWordSynced } -> SYNC_TIER_WORD
        lines.any { it.timeMs > 0L } -> SYNC_TIER_LINE
        else -> SYNC_TIER_PLAIN
    }

    private const val SYNC_TIER_PLAIN = 0
    private const val SYNC_TIER_LINE = 1
    private const val SYNC_TIER_WORD = 2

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
    private data class ItunesSearchResponse(
        val results: List<ItunesTrack> = emptyList(),
    )

    @Serializable
    internal data class ItunesTrack(
        val trackId: Long = 0L,
        val trackName: String = "",
        val artistName: String = "",
        val collectionName: String = "",
        val trackTimeMillis: Long = 0L,
    )

    @Serializable
    private data class RmmEnvelope(
        val hasLyrics: Boolean = false,
        val isrc: String? = null,
        val duration: Int? = null,
        val ttml: String? = null,
        val syncedLyrics: String? = null,
        val lineLyrics: List<RmmLine>? = null,
        val plainLyrics: String? = null,
    )

    @Serializable
    private data class RmmLine(
        val time: Double? = null,
        val text: String = "",
    )

    internal data class ScoredTrack(val track: ItunesTrack, val score: Int)
}
