package com.music.bitchord.data.lyrics

import com.music.bitchord.data.ai.SmartMatchVerifier
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.text.Normalizer
import java.util.Base64
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

/**
 * Word- and character-timed lyrics from PetitLyrics (プチリリ).
 *
 * Particularly strong for Japanese pop, anime, Vocaloid, and game soundtracks,
 * returning `<wsy>` XML with millisecond start and end timestamps per character
 * or word.
 *
 * Safeguards:
 * - Explicitly detects and rejects SyncPower encrypted binary LSD (`lyricsType = 2`,
 *   magic `MHDROBJT` / `MLRCOBJT`) so raw binary bytes are NEVER shown as mojibake,
 *   falling back cleanly to `<wsy>` (`lyricsType = 3`) or UTF-8 plain text (`lyricsType = 1`).
 * - Always inspects up to 10 candidates (never blindly accepts `maxCount = 1`) and
 *   strictly checks title, edition/version compatibility (`MIX`, `ソロ`, `TV Size`,
 *   `Short`, `Live`, `Acoustic`), artist overlap, duration (±10s), and synced timestamp span.
 * - Optionally uses [SmartMatchVerifier] LLM tie-breaking when multiple plausible
 *   candidates or ambiguous edition matches exist.
 */
object PetitLyrics {

    private const val ENDPOINT = "https://p1.petitlyrics.com/api/GetPetitLyricsData.php"
    private const val CLIENT_APP_ID = "p1110417"
    private const val TERMINAL_TYPE = "10"
    private const val DURATION_TIGHT_MS = 6_000L
    private const val DURATION_MAX_DRIFT_MS = 12_000L

    private val PLACEHOLDER_ARTISTS = setOf(
        "曲", "song", "video", "動画", "unknown artist", "various artists",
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
        val strippedArtist = cleanArtist.stripBrackets()
        val artistTokens = extractArtistTokens(cleanArtist)
        val primaryArtist = artistTokens.firstOrNull()

        val collected = LinkedHashMap<String, SongEntry>()
        fun collect(qTitle: String, qArtist: String) {
            if (qTitle.isBlank()) return
            val entries = searchCandidates(qTitle, qArtist, maxCount = 10)
            for (entry in entries) {
                val key = entry.lyricsId.ifBlank { "${entry.title}|${entry.artist}|${entry.durationMs}" }
                collected.putIfAbsent(key, entry)
            }
        }

        // 1. Exact title + artist
        if (cleanArtist.isNotEmpty()) {
            collect(cleanTitle, cleanArtist)
        }
        // 2. Bracket-stripped variants (still validated against full original title's edition markers below)
        if (strippedArtist.isNotEmpty() && (strippedTitle != cleanTitle || strippedArtist != cleanArtist)) {
            collect(strippedTitle, strippedArtist)
        }
        // 3. Primary artist token (multi-artist / CV splits)
        if (!primaryArtist.isNullOrBlank() && primaryArtist != strippedArtist) {
            collect(strippedTitle, primaryArtist)
            val nfkcPrimary = primaryArtist.nfkc()
            if (nfkcPrimary != primaryArtist) {
                collect(strippedTitle.nfkc(), nfkcPrimary)
            }
        }
        // 4. Title-only fallback when artist search yielded nothing strong
        val initialScored = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
        if (initialScored.isEmpty() || initialScored.first().score < 120) {
            for (qTitle in listOf(cleanTitle, strippedTitle, strippedTitle.nfkc()).distinct()) {
                collect(qTitle, "")
            }
        }

        val ranked = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
        if (ranked.isEmpty()) return@withContext null

        // Decode top candidates (up to 4) and validate each against LyricsSanity
        val decoded = mutableListOf<DecodedCandidate>()
        for (item in ranked.take(4)) {
            val lines = decodeOrFetchSong(item.entry) ?: continue
            if (!LyricsSanity.isValidLines(lines, durationMs)) continue
            val isSynced = lines.any { it.timeMs > 0L }
            val lastSec = lines.filterNot { it.isGap }.maxOfOrNull { it.timeMs }?.div(1000L)?.toInt()
            decoded += DecodedCandidate(
                scored = item,
                lines = lines,
                synced = isSynced,
                lastLineSec = lastSec,
            )
        }
        if (decoded.isEmpty()) return@withContext null

        // Optional LLM verification when configured and either multiple candidates exist
        // or the top match wasn't an exact title+artist+duration slam dunk
        if (SmartMatchVerifier.isConfigured() && (decoded.size > 1 || decoded.first().scored.score < 160)) {
            val llmInfos = decoded.mapIndexed { idx, cand ->
                SmartMatchVerifier.LyricsCandidateInfo(
                    index = idx,
                    title = cand.scored.entry.title,
                    artist = cand.scored.entry.artist,
                    album = cand.scored.entry.album,
                    durationSec = cand.scored.entry.durationMs.takeIf { it > 0L }?.div(1000L)?.toInt(),
                    synced = cand.synced,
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

        // Prefer synced over plain among valid top-scoring matches
        val best = decoded
            .sortedWith(
                compareByDescending<DecodedCandidate> { it.synced }
                    .thenByDescending { it.scored.score },
            )
            .first()
        best.lines
    }

    private fun searchCandidates(title: String, artist: String, maxCount: Int): List<SongEntry> {
        val xml = lyricsPostForm(
            url = ENDPOINT,
            form = buildMap {
                put("key_title", title)
                if (artist.isNotEmpty()) put("key_artist", artist)
                put("clientAppId", CLIENT_APP_ID)
                put("lyricsType", "3")
                put("terminalType", TERMINAL_TYPE)
                put("maxCount", maxCount.toString())
            },
        ) ?: return emptyList()
        return parseSongs(xml)
    }

    private fun scoreAndRank(
        candidates: List<SongEntry>,
        targetTitle: String,
        artistTokens: List<String>,
        durationMs: Long,
        album: String?,
    ): List<ScoredEntry> {
        if (candidates.isEmpty()) return emptyList()
        val normTargetFull = targetTitle.normalizeFull()
        val normTargetCore = targetTitle.normalizeCore()
        val romajiTargetCore = TrackMatcher.romajiOf(normTargetCore)
        val targetEditions = TrackMatcher.editionMarkersOf(targetTitle)
        val normAlbum = album?.normalizeCore().orEmpty()
        val normArtistTokens = artistTokens.map { it.normalizeCore() }.filter { it.isNotEmpty() }

        return candidates.mapNotNull { cand ->
            val candTitleFull = cand.title.normalizeFull()
            val candTitleCore = cand.title.normalizeCore()
            if (candTitleCore.isEmpty()) return@mapNotNull null

            // 1. Title check
            val titleExact = candTitleFull == normTargetFull || candTitleCore == normTargetCore
            val titleRomaji = !titleExact && romajiTargetCore.isNotEmpty() &&
                romajiTargetCore == TrackMatcher.romajiOf(candTitleCore)
            val titleContained = !titleExact && !titleRomaji &&
                normTargetCore.length >= 4 && candTitleCore.length >= 4 &&
                (candTitleCore.contains(normTargetCore) || normTargetCore.contains(candTitleCore))
            if (!titleExact && !titleRomaji && !titleContained) return@mapNotNull null

            // 2. Edition / version check (block Original vs MIX / Solo / TV Size / Short / Live / Acoustic)
            val candEditions = TrackMatcher.editionMarkersOf(cand.title)
            val editionsMatch = targetEditions == candEditions
            if (!editionsMatch) {
                // Allow a clean original lyric ONLY for same-length character solo / remix if duration
                // matches tightly? NO — user explicitly reported version/timing mismatches on MIX/Solo/Short!
                // Reject any mismatch involving cut lengths (TV Size / Short / Game Size / Instrumental)
                // or distinct mixes/arranges/solos.
                return@mapNotNull null
            }

            // 3. Duration check (hard reject > 12s drift when both sides state a duration)
            val durationDrift = if (durationMs > 0L && cand.durationMs > 0L) {
                abs(cand.durationMs - durationMs)
            } else {
                null
            }
            if (durationDrift != null && durationDrift > DURATION_MAX_DRIFT_MS) {
                return@mapNotNull null
            }

            // 4. Artist / album check
            val candArtistNorm = cand.artist.normalizeCore()
            val candArtistTokens = extractArtistTokens(cand.artist).map { it.normalizeCore() }.filter { it.isNotEmpty() }
            val artistExact = normArtistTokens.isNotEmpty() &&
                normArtistTokens.any { t ->
                    candArtistNorm == t || candArtistTokens.any { ct -> ct == t }
                }
            val artistPartial = !artistExact && normArtistTokens.isNotEmpty() &&
                normArtistTokens.any { t ->
                    (t.length >= 2 && candArtistNorm.contains(t)) ||
                        candArtistTokens.any { ct -> ct.length >= 2 && (ct.contains(t) || t.contains(ct)) }
                }
            val albumMatches = normAlbum.length >= 3 && cand.album.normalizeCore().contains(normAlbum)

            // Require artist or album agreement unless exact title + very tight duration (<= 5s)
            val strongIdentity = artistExact || artistPartial || albumMatches ||
                (normArtistTokens.isEmpty() && titleExact) ||
                (titleExact && durationDrift != null && durationDrift <= 5_000L)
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
                    durationDrift <= 3_000L -> 40
                    durationDrift <= DURATION_TIGHT_MS -> 25
                    else -> 10
                }
            }
            if (cand.lyricsType == 3 || cand.availableLyricsType >= 3) {
                score += 20
            }
            ScoredEntry(cand, score)
        }.sortedByDescending { it.score }
    }

    private fun decodeOrFetchSong(song: SongEntry): List<LyricLine>? {
        // 1. Try inline payload if it is already valid <wsy> / LRC / clean UTF-8 (NEVER LSD binary!)
        if (song.lyricsData.isNotBlank() && song.lyricsType != 2) {
            decodeSongLyrics(song)?.let { return it }
        }
        if (song.lyricsId.isBlank()) return null

        // 2. Explicitly request <wsy> word-synced XML (lyricsType = 3) if available
        if (song.availableLyricsType == 0 || song.availableLyricsType >= 3) {
            val detailXml = lyricsPostForm(
                url = ENDPOINT,
                form = mapOf(
                    "key_lyricsId" to song.lyricsId,
                    "clientAppId" to CLIENT_APP_ID,
                    "lyricsType" to "3",
                    "terminalType" to TERMINAL_TYPE,
                    "maxCount" to "1",
                ),
            )
            val detailSong = detailXml?.let { parseSongs(it).firstOrNull() }
            if (detailSong != null && detailSong.lyricsData.isNotBlank() && detailSong.lyricsType != 2) {
                decodeSongLyrics(detailSong)?.let { return it }
            }
        }

        // 3. Fallback to clean UTF-8 plain text (lyricsType = 1) when track only has LSD (type 2) or plain (type 1).
        // LyricsRepository.pick() still prefers any synced provider ahead of this plain-text fallback,
        // and we will NEVER display garbled MHDROBJT/MLRCOBJT binary bytes.
        val plainXml = lyricsPostForm(
            url = ENDPOINT,
            form = mapOf(
                "key_lyricsId" to song.lyricsId,
                "clientAppId" to CLIENT_APP_ID,
                "lyricsType" to "1",
                "terminalType" to TERMINAL_TYPE,
                "maxCount" to "1",
            ),
        ) ?: return null
        val plainSong = parseSongs(plainXml).firstOrNull() ?: return null
        if (plainSong.lyricsType == 2) return null
        return decodeSongLyrics(plainSong)
    }

    internal fun decodeSongLyrics(song: SongEntry): List<LyricLine>? {
        if (song.lyricsData.isBlank()) return null
        // SyncPower LSD binary format (lyricsType == 2) is encrypted binary (`MHDROBJT,2.00` + `MLRCOBJT`)
        // and must NEVER be decoded as UTF-8 plain lyrics.
        if (song.lyricsType == 2) return null

        val rawBytes = runCatching { Base64.getDecoder().decode(song.lyricsData.trim()) }.getOrNull()
            ?: return null
        val decoded = rawBytes.toString(Charsets.UTF_8).trim()
        if (decoded.isEmpty()) return null
        if (LyricsSanity.isGarbledOrBinary(decoded)) return null

        return when {
            decoded.startsWith("<wsy", ignoreCase = true) || song.lyricsType == 3 ->
                parseWsy(decoded).takeIf { it.isNotEmpty() }
            else ->
                EnhancedLrc.parse(decoded)
                    .ifEmpty { LrcLib.parseLrc(decoded) }
                    .ifEmpty { plainLines(decoded) }
                    .takeIf { it.isNotEmpty() }
        }
    }

    internal fun parseWsy(wsyXml: String): List<LyricLine> = runCatching {
        val document = newXmlDocument(wsyXml) ?: return emptyList()
        val lineNodes = document.getElementsByTagName("line")
        val lines = ArrayList<LyricLine>(lineNodes.length)

        for (i in 0 until lineNodes.length) {
            val lineEl = lineNodes.item(i) as? Element ?: continue
            val rawLineString = lineEl.childText("linestring")
            val lineText = rawLineString.trim()
            if (lineText.isEmpty()) continue

            val wordNodes = lineEl.getElementsByTagName("word")
            val timedWords = ArrayList<TimedRun>(wordNodes.length)
            var firstStartMs: Long? = null

            for (w in 0 until wordNodes.length) {
                val wordEl = wordNodes.item(w) as? Element ?: continue
                val startMs = wordEl.childText("starttime").trim().toLongOrNull() ?: continue
                val endMs = wordEl.childText("endtime").trim().toLongOrNull() ?: startMs
                val wordString = wordEl.childText("wordstring")
                if (startMs > 0L && firstStartMs == null) {
                    firstStartMs = startMs
                }
                if (startMs > 0L || endMs > 0L) {
                    timedWords += TimedRun(startMs, maxOf(startMs, endMs), wordString)
                }
            }

            val words = wordsFromRuns(timedWords, spacingIsExplicit = true)
            when {
                // Whole-line timestamp dressed as a single <word>
                words.size == 1 && timedWords.size == 1 && lineText.length > 4 -> {
                    val only = words.first()
                    lines += LyricLine(
                        timeMs = only.startMs,
                        text = lineText,
                        sungUntilMs = only.endMs.takeIf { it > only.startMs },
                    )
                }
                words.isNotEmpty() -> {
                    val lineStart = words.first().startMs
                    val lineEnd = words.last().endMs
                    lines += LyricLine(
                        timeMs = lineStart,
                        text = lineText,
                        words = words,
                        sungUntilMs = lineEnd.takeIf { it > lineStart },
                    )
                }
                firstStartMs != null -> {
                    lines += LyricLine(timeMs = firstStartMs, text = lineText)
                }
                else -> {
                    lines += LyricLine(timeMs = 0L, text = lineText)
                }
            }
        }

        if (lines.any { it.timeMs > 0L }) {
            lines.sortedBy { it.timeMs }.withInstrumentalGaps()
        } else {
            lines
        }
    }.getOrDefault(emptyList())

    private fun parseSongs(xml: String): List<SongEntry> = runCatching {
        val document = newXmlDocument(xml) ?: return emptyList()
        val nodes = document.getElementsByTagName("song")
        val songs = ArrayList<SongEntry>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            songs += SongEntry(
                lyricsId = el.childText("lyricsId").trim(),
                title = el.childText("title").trim(),
                artist = el.childText("artist").trim(),
                album = el.childText("album").trim(),
                lyricsType = el.childText("lyricsType").trim().toIntOrNull() ?: 0,
                availableLyricsType = el.childText("availableLyricsType").trim().toIntOrNull() ?: 0,
                durationMs = el.childText("duration").trim().toLongOrNull() ?: 0L,
                lyricsData = el.childText("lyricsData").trim(),
            )
        }
        songs
    }.getOrDefault(emptyList())

    private fun plainLines(text: String): List<LyricLine> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { LyricLine(timeMs = 0L, text = it) }
            .toList()

    private fun newXmlDocument(xml: String): org.w3c.dom.Document? = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { isExpandEntityReferences = false }
        }
        factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
    }.getOrNull()

    private fun Element.childText(tagName: String): String {
        val children = childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) as? Element ?: continue
            if (node.tagName.equals(tagName, ignoreCase = true)) {
                return node.textContent.orEmpty()
            }
        }
        return ""
    }

    private fun String.nfkc(): String =
        Normalizer.normalize(this, Normalizer.Form.NFKC)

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

    private fun extractArtistTokens(rawArtist: String): List<String> {
        if (rawArtist.isBlank()) return emptyList()
        return rawArtist
            .stripBrackets()
            .split(Regex("""[,、&＆/／・×]|\s+(?i)(feat|ft|featuring|with|cv)\.?\s+"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.lowercase() !in PLACEHOLDER_ARTISTS }
            .distinct()
    }

    internal data class SongEntry(
        val lyricsId: String,
        val title: String,
        val artist: String,
        val album: String,
        val lyricsType: Int,
        val availableLyricsType: Int,
        val durationMs: Long,
        val lyricsData: String,
    )

    private data class ScoredEntry(val entry: SongEntry, val score: Int)

    private data class DecodedCandidate(
        val scored: ScoredEntry,
        val lines: List<LyricLine>,
        val synced: Boolean,
        val lastLineSec: Int?,
    )
}
