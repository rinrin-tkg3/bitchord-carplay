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
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

/**
 * Word-, character-, and line-timed lyrics from PetitLyrics (プチリリ).
 *
 * Particularly strong for Japanese pop, anime, Vocaloid, and game soundtracks:
 * - Tier 3 (`<wsy>` XML, `lyricsType = 3`): millisecond start and end timestamps
 *   per character or word.
 * - Tier 2 (SyncPower LSY binary, `lyricsType = 2`, magic `MHDROBJT` / `MLRCOBJT`):
 *   XOR-masked centisecond per-line timestamps paired with the exact same `lyricsId`'s
 *   tier-1 UTF-8 lyric text, reconstructed cleanly with 16-bit rollover unwrapping.
 * - Tier 1 (UTF-8 plain text / LRC, `lyricsType = 1`): safe fallback when no timing
 *   payload is available or decodable.
 *
 * Safeguards:
 * - Classifies payloads by actual decoded bytes (stripping UTF-8 BOM and XML prologues
 *   so `<?xml ...?><wsy>` is always recognized as word-synced), and validates LSY header
 *   geometry (`0xcc + 2*lineCount + lineLength*lineCount == size`) and exact line-count
 *   alignment so raw binary bytes or misaligned lines are NEVER surfaced.
 * - Always inspects up to 10 candidates (never blindly accepts `maxCount = 1`) and
 *   strictly checks title, edition/version compatibility (`MIX`, `ソロ`, `TV Size`,
 *   `Short`, `Live`, `Acoustic`), artist overlap, duration (±12s), and synced span.
 * - Prefers word-synced > line-synced > plain text across validated candidates, and
 *   optionally uses [SmartMatchVerifier] LLM tie-breaking when ambiguous.
 */
object PetitLyrics {

    private data class SdkClient(
        val endpoint: String,
        val clientAppId: String,
        val terminalType: String,
    )

    private val SDK_CLIENTS = listOf(
        SdkClient("https://p1.petitlyrics.com/api/GetPetitLyricsData.php", "p1110417", "10"),
        SdkClient("https://p0.petitlyrics.com/api/GetPetitLyricsData.php", "p1232089", "4"),
        SdkClient("https://on.petitlyrics.com/api/GetPetitLyricsData.php", "on354007", "0"),
    )
    private val activeClientIdx = AtomicInteger(0)
    private const val STATUS_OK = "00000000"
    private const val STATUS_UNKNOWN_CLIENT = "8170f003"
    private const val DURATION_TIGHT_MS = 6_000L
    private const val DURATION_MAX_DRIFT_MS = 12_000L

    // Verified SyncPower LSY (lyricsType = 2) binary container offsets.
    private const val LSY_KEY_SWITCH_FLAG_OFF = 0x19
    private const val LSY_PROTECTION_ID_OFF = 0x1a
    private const val LSY_LINE_COUNT_OFF = 0x38
    private const val LSY_LINE_LENGTH_OFF = 0x42
    private const val LSY_PAYLOAD_START = 0xcc
    private const val LSY_MAX_LINES = 10_000
    private const val LSY_WRAP_CS = 65_536L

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
            val entries = searchCandidates(qTitle, qArtist, maxCount = 15)
            for (entry in entries) {
                val key = entry.lyricsId.ifBlank { "${entry.title}|${entry.artist}|${entry.durationMs}" }
                val existing = collected[key]
                // Keep whichever copy carries inline lyricsData (or higher tier).
                if (existing == null ||
                    (existing.lyricsData.isBlank() && entry.lyricsData.isNotBlank()) ||
                    entry.lyricsType > existing.lyricsType
                ) {
                    collected[key] = entry
                }
            }
        }

        fun hasStrongCandidate(): Boolean {
            val top = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
                .firstOrNull() ?: return false
            return top.score >= 150 && top.entry.lyricsData.isNotBlank()
        }

        // 1. Exact title + artist
        if (cleanArtist.isNotEmpty()) {
            collect(cleanTitle, cleanArtist)
        }
        // 2. Bracket-stripped variants (still validated against full original title's edition markers below)
        if (!hasStrongCandidate() &&
            strippedArtist.isNotEmpty() &&
            (strippedTitle != cleanTitle || strippedArtist != cleanArtist)
        ) {
            collect(strippedTitle, strippedArtist)
        }
        // 3. Primary artist token (multi-artist / CV splits)
        if (!hasStrongCandidate() && !primaryArtist.isNullOrBlank() && primaryArtist != strippedArtist) {
            collect(strippedTitle, primaryArtist)
            val nfkcPrimary = primaryArtist.nfkc()
            if (!hasStrongCandidate() && nfkcPrimary != primaryArtist) {
                collect(strippedTitle.nfkc(), nfkcPrimary)
            }
        }
        // 4. Title-only fallback when artist search yielded nothing strong
        val initialScored = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
        if (initialScored.isEmpty() || initialScored.first().score < 120) {
            for (qTitle in listOf(cleanTitle, strippedTitle, strippedTitle.nfkc()).distinct()) {
                collect(qTitle, "")
                if (hasStrongCandidate()) break
            }
        }

        val ranked = scoreAndRank(collected.values.toList(), cleanTitle, artistTokens, durationMs, album)
        if (ranked.isEmpty()) return@withContext null

        // Decode top candidates (up to 4) and validate each against LyricsSanity.
        // Stop early as soon as a top-scoring candidate delivers true word-synced lyrics.
        val decoded = mutableListOf<DecodedCandidate>()
        for (item in ranked.take(4)) {
            val lines = decodeOrFetchSong(item.entry) ?: continue
            if (!LyricsSanity.isValidLines(lines, durationMs)) continue
            val syncTier = syncTierOf(lines)
            val lastSec = lines.filterNot { it.isGap }.maxOfOrNull { it.timeMs }?.div(1000L)?.toInt()
            val cand = DecodedCandidate(
                scored = item,
                lines = lines,
                syncTier = syncTier,
                lastLineSec = lastSec,
            )
            decoded += cand
            if (syncTier == SYNC_TIER_WORD && item.score >= 150) break
            // Once we have a strong line-synced match and no remaining candidate advertises
            // word-sync (availableLyricsType >= 3), no need to spend extra round trips.
            if (syncTier >= SYNC_TIER_LINE && item.score >= 160 &&
                ranked.drop(decoded.size).take(4 - decoded.size).none { it.entry.availableLyricsType >= 3 && it.entry.lyricsType == 3 }
            ) {
                break
            }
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

        // Prefer word-synced > line-synced > plain among valid top-scoring matches
        val best = decoded
            .sortedWith(
                compareByDescending<DecodedCandidate> { it.syncTier }
                    .thenByDescending { it.scored.score },
            )
            .first()
        best.lines
    }

    private fun postPetitForm(form: Map<String, String>): String? {
        val count = SDK_CLIENTS.size
        repeat(count) {
            val idx = Math.floorMod(activeClientIdx.get(), count)
            val client = SDK_CLIENTS[idx]
            val body = LinkedHashMap<String, String>(form.size + 2).apply {
                putAll(form)
                put("clientAppId", client.clientAppId)
                put("terminalType", client.terminalType)
            }
            val xml = lyricsPostForm(client.endpoint, body)
            if (xml != null) {
                val status = parseResponseStatus(xml)
                if (status == STATUS_OK) return xml
                if (status != STATUS_UNKNOWN_CLIENT && status != null) {
                    // Valid XML error unrelated to clientAppId rotation (e.g. parameter error).
                    return xml
                }
            }
            // Transport failure or revoked clientAppId: rotate to the next public SDK client.
            activeClientIdx.compareAndSet(idx, (idx + 1) % count)
        }
        return null
    }

    private fun parseResponseStatus(xml: String): String? {
        val start = xml.indexOf("<status>")
        if (start < 0) return null
        val end = xml.indexOf("</status>", start + 8)
        if (end < 0) return null
        return xml.substring(start + 8, end).trim()
    }

    private fun searchCandidates(title: String, artist: String, maxCount: Int): List<SongEntry> {
        val xml = postPetitForm(
            form = buildMap {
                put("key_title", title)
                if (artist.isNotEmpty()) put("key_artist", artist)
                put("lyricsType", "3")
                put("maxCount", maxCount.toString())
            },
        ) ?: return emptyList()
        return parseSongs(xml)
    }

    private fun fetchByLyricsId(lyricsId: String, lyricsType: Int): SongEntry? {
        if (lyricsId.isBlank()) return null
        val xml = postPetitForm(
            form = mapOf(
                "key_lyricsId" to lyricsId,
                "lyricsType" to lyricsType.toString(),
                "maxCount" to "1",
            ),
        ) ?: return null
        val songs = parseSongs(xml)
        return songs.firstOrNull { it.lyricsId == lyricsId } ?: songs.firstOrNull()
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
            score += when {
                cand.lyricsType == 3 -> 25
                cand.availableLyricsType >= 3 -> 15
                cand.lyricsType == 2 || cand.availableLyricsType == 2 -> 10
                else -> 0
            }
            if (cand.isOfficial && (durationDrift == null || durationDrift <= 2_000L)) {
                score += 10
            }
            ScoredEntry(cand, score)
        }.sortedByDescending { it.score }
    }

    private fun decodeOrFetchSong(song: SongEntry): List<LyricLine>? {
        // 1. Obtain the best payload available: if inline data is missing OR was downgraded
        //    below the song's advertised availableLyricsType, re-fetch pinned by lyricsId.
        val needsUpgradeFetch = song.lyricsData.isBlank() ||
            (song.lyricsType < 2 && song.availableLyricsType >= 2)
        val effectiveSong = if (!needsUpgradeFetch) {
            song
        } else {
            fetchByLyricsId(song.lyricsId, lyricsType = 3)
                ?: song.takeIf { it.lyricsData.isNotBlank() }
                ?: return null
        }

        val rawBytes = decodeBase64(effectiveSong.lyricsData)
        if (rawBytes != null) {
            when (classifyPayload(rawBytes, effectiveSong.lyricsType)) {
                PayloadKind.WORD_SYNC -> {
                    val xml = rawBytes.toString(Charsets.UTF_8).stripUtf8Bom().trim()
                    parseWsy(xml).takeIf { it.isNotEmpty() }?.let { return it }
                }
                PayloadKind.LINE_SYNC -> {
                    // Decode LSY centisecond timestamps and pair with the exact same lyricsId's plain text.
                    val timingsMs = decodeLsyTimings(rawBytes)
                    val plainText = fetchPlainTextForLyricsId(effectiveSong.lyricsId)
                    if (timingsMs != null && plainText != null) {
                        zipLsyWithPlainText(timingsMs, plainText)?.takeIf { it.isNotEmpty() }?.let { return it }
                    }
                    // If line-sync pairing failed, still return clean UTF-8 plain text rather than binary garbage.
                    if (plainText != null) {
                        parsePlainOrLrc(plainText)?.let { return it }
                    }
                    return null
                }
                PayloadKind.TEXT -> {
                    val text = rawBytes.toString(Charsets.UTF_8).stripUtf8Bom().trim()
                    if (!LyricsSanity.isGarbledOrBinary(text)) {
                        parsePlainOrLrc(text)?.let { return it }
                    }
                }
            }
        }

        // 2. Clean UTF-8 plain text fallback (lyricsType = 1) pinned by lyricsId.
        val plainText = fetchPlainTextForLyricsId(song.lyricsId) ?: return null
        return parsePlainOrLrc(plainText)
    }

    private fun fetchPlainTextForLyricsId(lyricsId: String): String? {
        val plainSong = fetchByLyricsId(lyricsId, lyricsType = 1) ?: return null
        val bytes = decodeBase64(plainSong.lyricsData) ?: return null
        if (classifyPayload(bytes, plainSong.lyricsType) == PayloadKind.LINE_SYNC) return null
        val text = bytes.toString(Charsets.UTF_8).stripUtf8Bom()
        if (text.isBlank() || LyricsSanity.isGarbledOrBinary(text)) return null
        return text
    }

    internal fun decodeSongLyrics(song: SongEntry): List<LyricLine>? {
        if (song.lyricsData.isBlank()) return null
        val rawBytes = decodeBase64(song.lyricsData) ?: return null
        return when (classifyPayload(rawBytes, song.lyricsType)) {
            PayloadKind.LINE_SYNC -> null // Requires companion tier-1 text via decodeOrFetchSong / zipLsyWithPlainText
            PayloadKind.WORD_SYNC -> {
                val decoded = rawBytes.toString(Charsets.UTF_8).stripUtf8Bom().trim()
                if (decoded.isEmpty() || LyricsSanity.isGarbledOrBinary(decoded)) return null
                parseWsy(decoded).takeIf { it.isNotEmpty() }
            }
            PayloadKind.TEXT -> {
                val decoded = rawBytes.toString(Charsets.UTF_8).stripUtf8Bom().trim()
                if (decoded.isEmpty() || LyricsSanity.isGarbledOrBinary(decoded)) return null
                parsePlainOrLrc(decoded)
            }
        }
    }

    private fun parsePlainOrLrc(text: String): List<LyricLine>? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || LyricsSanity.isGarbledOrBinary(trimmed)) return null
        return EnhancedLrc.parse(trimmed)
            .ifEmpty { LrcLib.parseLrc(trimmed) }
            .ifEmpty { plainLines(trimmed) }
            .takeIf { it.isNotEmpty() }
    }

    internal enum class PayloadKind { WORD_SYNC, LINE_SYNC, TEXT }

    /**
     * Classifies a decoded PetitLyrics payload from its actual bytes rather than
     * blindly trusting `<lyricsType>`, stripping UTF-8 BOM and XML prologues so
     * `<?xml version="1.0" encoding="UTF-8"?><wsy>` is always treated as word-synced.
     */
    internal fun classifyPayload(rawBytes: ByteArray, declaredType: Int = 0): PayloadKind {
        if (rawBytes.isEmpty()) return PayloadKind.TEXT
        // Detect binary LSY container (`MHDROBJT` / NUL bytes / valid LSY header) first.
        if (isLsyBinary(rawBytes)) return PayloadKind.LINE_SYNC
        val text = rawBytes.toString(Charsets.UTF_8)
        if (stripXmlPrologue(text).startsWith("<wsy", ignoreCase = true)) {
            return PayloadKind.WORD_SYNC
        }
        if (declaredType == 2) return PayloadKind.LINE_SYNC
        if (declaredType == 3 && !LyricsSanity.isGarbledOrBinary(text)) return PayloadKind.WORD_SYNC
        return PayloadKind.TEXT
    }

    private fun isLsyBinary(raw: ByteArray): Boolean {
        if (raw.size >= 8 &&
            raw[0] == 'M'.code.toByte() &&
            raw[1] == 'H'.code.toByte() &&
            raw[2] == 'D'.code.toByte() &&
            raw[3] == 'R'.code.toByte() &&
            raw[4] == 'O'.code.toByte() &&
            raw[5] == 'B'.code.toByte() &&
            raw[6] == 'J'.code.toByte() &&
            raw[7] == 'T'.code.toByte()
        ) {
            return true
        }
        if (raw.size >= 4 &&
            raw[0] == 'l'.code.toByte() &&
            raw[1] == 's'.code.toByte() &&
            raw[2] == 'y'.code.toByte() &&
            raw[3] == 0.toByte()
        ) {
            return true
        }
        return raw.any { it == 0.toByte() }
    }

    /**
     * Reproduces SyncPower's one-time per-payload XOR key schedule from the LSY header:
     * when the switch flag at `0x19` is non-zero, swaps adjacent 2-bit pairs within
     * the inner bits of the 16-bit little-endian protection id at `0x1a`.
     */
    internal fun deriveLsyKey(protectionId: Int, switchFlag: Boolean): Int {
        val k = protectionId and 0xFFFF
        if (!switchFlag) return k
        return ((k and 0x0003) or
            ((k and 0x000c) shl 2) or
            ((k and 0x0030) ushr 2) or
            ((k and 0x00c0) shl 2) or
            ((k and 0x0300) ushr 2) or
            ((k and 0x0c00) shl 2) or
            ((k and 0x3000) ushr 2) or
            (k and 0xc000)) and 0xFFFF
    }

    /**
     * Decodes per-line cue timestamps (in milliseconds) from a SyncPower LSY (`lyricsType = 2`)
     * binary blob, unwrapping 16-bit centisecond rollover (~10.9 minutes) on the raw sequence.
     * Returns null when the container header or byte geometry is invalid.
     */
    internal fun decodeLsyTimings(raw: ByteArray): List<Long>? {
        if (raw.size < LSY_PAYLOAD_START) return null
        val lineCountLong = readU32LE(raw, LSY_LINE_COUNT_OFF)
        if (lineCountLong <= 0L || lineCountLong > LSY_MAX_LINES) return null
        val lineCount = lineCountLong.toInt()

        val timingsEnd = LSY_PAYLOAD_START + 2 * lineCount
        if (raw.size < timingsEnd) return null

        val lineLength = readU16LE(raw, LSY_LINE_LENGTH_OFF)
        if (lineLength > 0) {
            val expectedSize = timingsEnd.toLong() + lineLength.toLong() * lineCount.toLong()
            if (raw.size.toLong() != expectedSize) return null
        }

        val switchFlag = raw[LSY_KEY_SWITCH_FLAG_OFF].toInt() != 0
        val protectionId = readU16LE(raw, LSY_PROTECTION_ID_OFF)
        val key = deriveLsyKey(protectionId, switchFlag)

        val out = ArrayList<Long>(lineCount)
        var wraps = 0L
        var prevCs = 0
        for (i in 0 until lineCount) {
            val cs = readU16LE(raw, LSY_PAYLOAD_START + 2 * i) xor key
            if (i > 0 && cs < prevCs) {
                wraps++
            }
            prevCs = cs
            out += (cs.toLong() + wraps * LSY_WRAP_CS) * 10L
        }
        return out
    }

    /**
     * Pairs decoded LSY millisecond cue times with the companion `lyricsType = 1` UTF-8
     * plain lyric text fetched for the exact same `lyricsId`.
     *
     * Drops only trailing blank lines beyond [timingsMs] (a trailing newline is standard);
     * interior blank lines are preserved because LSY often stamps empty break rows to mark
     * instrumental gaps / end-of-phrase cues. A line-count mismatch returns null rather than
     * emitting silently misaligned lyrics.
     */
    internal fun zipLsyWithPlainText(timingsMs: List<Long>, plainText: String): List<LyricLine>? {
        if (timingsMs.isEmpty()) return null
        val rawRows = plainText.replace("\r\n", "\n").replace('\r', '\n').split('\n').toMutableList()
        while (rawRows.size > timingsMs.size && rawRows.last().isBlank()) {
            rawRows.removeAt(rawRows.lastIndex)
        }
        if (rawRows.size != timingsMs.size) return null

        val lines = ArrayList<LyricLine>(timingsMs.size)
        for (i in timingsMs.indices) {
            val text = rawRows[i].replace('\u3000', ' ').trim()
            if (text.isEmpty()) continue
            val startMs = timingsMs[i].coerceAtLeast(0L)
            val nextMs = timingsMs.getOrNull(i + 1)
            val sungUntilMs = nextMs?.takeIf { it > startMs }
            lines += LyricLine(
                timeMs = startMs,
                text = text,
                sungUntilMs = sungUntilMs,
            )
        }
        if (lines.isEmpty()) return null
        return if (lines.any { it.timeMs > 0L }) {
            lines.sortedBy { it.timeMs }.withInstrumentalGaps()
        } else {
            lines
        }
    }

    internal fun parseWsy(wsyXml: String): List<LyricLine> = runCatching {
        val cleanedXml = wsyXml.stripUtf8Bom().trim()
        val document = newXmlDocument(cleanedXml) ?: return emptyList()
        val lineNodes = document.getElementsByTagName("line")
        val lines = ArrayList<LyricLine>(lineNodes.length)

        for (i in 0 until lineNodes.length) {
            val lineEl = lineNodes.item(i) as? Element ?: continue
            val rawLineString = lineEl.childText("linestring")
            val wordNodes = lineEl.getElementsByTagName("word")
            val timedWords = ArrayList<TimedRun>(wordNodes.length)
            var firstStartMs: Long? = null

            for (w in 0 until wordNodes.length) {
                val wordEl = wordNodes.item(w) as? Element ?: continue
                val startMs = wordEl.childText("starttime").trim().toLongOrNull() ?: continue
                val endMs = wordEl.childText("endtime").trim().toLongOrNull() ?: startMs
                val wordString = wordEl.childText("wordstring")
                val safeStart = startMs.coerceAtLeast(0L)
                val safeEnd = maxOf(safeStart, endMs)
                if (firstStartMs == null) {
                    firstStartMs = safeStart
                }
                if (wordString.isNotEmpty() || safeStart > 0L || safeEnd > 0L) {
                    timedWords += TimedRun(safeStart, safeEnd, wordString)
                }
            }

            val lineText = rawLineString.trim().ifEmpty {
                timedWords.joinToString("") { it.raw }.trim()
            }
            if (lineText.isEmpty()) continue

            // Only treat whitespace as explicit syllable boundaries when at least one <wordstring>
            // actually carries whitespace; otherwise Latin <word> elements without spaces
            // (e.g. <wordstring>Lorem</wordstring><wordstring>ipsum</wordstring>) stay distinct words
            // while Japanese characters remain individually timed either way.
            val hasExplicitSpacing = timedWords.any { it.raw.any(Char::isWhitespace) }
            val words = wordsFromRuns(timedWords, spacingIsExplicit = hasExplicitSpacing)
            val distinctNonBlankStarts = timedWords
                .filter { it.raw.isNotBlank() }
                .map { it.startMs }
                .distinct()
                .size
            when {
                // Whole-line timestamp dressed as a single <word> or identical timestamps across all words
                (words.size == 1 && timedWords.size == 1 && lineText.length > 4) ||
                    (words.size > 1 && distinctNonBlankStarts <= 1 && lineText.length > 4) -> {
                    val lineStart = words.first().startMs
                    val lineEnd = words.last().endMs
                    lines += LyricLine(
                        timeMs = lineStart,
                        text = lineText,
                        sungUntilMs = lineEnd.takeIf { it > lineStart },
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

        if (lines.any { it.timeMs > 0L || (it.sungUntilMs ?: 0L) > 0L }) {
            lines.sortedBy { it.timeMs }.withInstrumentalGaps()
        } else {
            lines
        }
    }.getOrDefault(emptyList())

    private fun decodeBase64(encoded: String): ByteArray? {
        val compact = encoded.replace(Regex("""\s+"""), "")
        if (compact.isEmpty()) return null
        return runCatching { Base64.getDecoder().decode(compact) }.getOrNull()
    }

    private fun String.stripUtf8Bom(): String = removePrefix("\uFEFF")

    private fun stripXmlPrologue(raw: String): String {
        var s = raw.stripUtf8Bom().trimStart()
        while (true) {
            s = when {
                s.startsWith("<?") -> {
                    val end = s.indexOf("?>")
                    if (end < 0) return s
                    s.substring(end + 2).trimStart()
                }
                s.startsWith("<!--") -> {
                    val end = s.indexOf("-->")
                    if (end < 0) return s
                    s.substring(end + 3).trimStart()
                }
                else -> return s
            }
        }
    }

    private fun readU16LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32LE(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    private fun syncTierOf(lines: List<LyricLine>): Int = when {
        lines.any { it.isWordSynced } -> SYNC_TIER_WORD
        lines.any { it.timeMs > 0L } -> SYNC_TIER_LINE
        else -> SYNC_TIER_PLAIN
    }

    private const val SYNC_TIER_PLAIN = 0
    private const val SYNC_TIER_LINE = 1
    private const val SYNC_TIER_WORD = 2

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
                isOfficial = el.childText("isOfficial").trim() == "1",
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
        val isOfficial: Boolean = false,
    )

    private data class ScoredEntry(val entry: SongEntry, val score: Int)

    private data class DecodedCandidate(
        val scored: ScoredEntry,
        val lines: List<LyricLine>,
        val syncTier: Int,
        val lastLineSec: Int?,
    ) {
        val synced: Boolean get() = syncTier > SYNC_TIER_PLAIN
    }
}
