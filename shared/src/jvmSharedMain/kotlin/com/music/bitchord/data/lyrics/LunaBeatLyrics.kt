package com.music.bitchord.data.lyrics

import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.text.Normalizer

/**
 * Community syllable-synced TTML lyrics from LunaBeat TTML Hub
 * (`2755337087.github.io/ttml-hub`).
 *
 * The ~1.6 MB song index is cached in memory for 12 hours behind a single-flight
 * [Mutex]. On expiry, only `manifest.json` is fetched unless the revision changed.
 * Failed loads enter a 5-minute cooldown so offline/flaky networks are not spammed.
 */
object LunaBeatLyrics {

    private const val BASE_URL = "https://2755337087.github.io/ttml-hub/"
    private const val MANIFEST_URL = "${BASE_URL}api/v1/manifest.json"
    private const val INDEX_URL = "${BASE_URL}api/v1/songs.json"
    private const val INDEX_TTL_MS = 12L * 3_600_000L
    private const val FAILURE_COOLDOWN_MS = 5L * 60_000L

    private val COVER_OR_VARIANT_MARKERS = Regex(
        """(?i)(翻自|翻唱|cover|オルゴール|music\s*box|八音盒|伴奏|off\s*vocal|instrumental|カラオケ|karaoke|piano\s*ver|ピアノ|guitar\s*ver|remix|dj版|sped\s*up|nightcore|8d|mashup)""",
    )

    private val indexMutex = Mutex()
    @Volatile private var cachedEntries: List<IndexEntry> = emptyList()
    @Volatile private var cachedRevision: String = ""
    @Volatile private var cachedAtMs: Long = 0L
    @Volatile private var lastFailureMs: Long = 0L

    suspend fun lyrics(
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
    ): List<LyricLine>? = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) return@withContext null

        val entries = loadIndex()
        if (entries.isEmpty()) return@withContext null

        val artistTokens = NetEaseLyrics.extractArtistTokens(cleanArtist)
        val matches = findBestMatches(entries, cleanTitle, artistTokens, album)
        if (matches.isEmpty()) return@withContext null

        var bestFallback: List<LyricLine>? = null
        for (entry in matches.take(2)) {
            val path = entry.song.path.trimStart('/')
            if (path.isEmpty()) continue
            val ttml = lyricsGet(BASE_URL + path) ?: continue
            val lines = TtmlLyrics.parse(ttml)
            if (lines.isEmpty() || !LyricsSanity.isValidLines(lines, durationMs)) continue
            if (lines.any { it.isWordSynced }) return@withContext lines
            if (bestFallback == null) bestFallback = lines
        }
        bestFallback
    }

    private suspend fun loadIndex(): List<IndexEntry> {
        val now = System.currentTimeMillis()
        val existing = cachedEntries
        if (existing.isNotEmpty() && now - cachedAtMs < INDEX_TTL_MS) {
            return existing
        }
        if (lastFailureMs > 0L && now - lastFailureMs < FAILURE_COOLDOWN_MS) {
            return existing
        }

        return indexMutex.withLock {
            val lockedNow = System.currentTimeMillis()
            if (cachedEntries.isNotEmpty() && lockedNow - cachedAtMs < INDEX_TTL_MS) {
                return@withLock cachedEntries
            }
            if (lastFailureMs > 0L && lockedNow - lastFailureMs < FAILURE_COOLDOWN_MS) {
                return@withLock cachedEntries
            }

            val manifestBody = lyricsGet(MANIFEST_URL)
            val manifestRev = manifestBody
                ?.let { runCatching { lyricsJson.decodeFromString<Manifest>(it) }.getOrNull() }
                ?.revision.orEmpty()

            if (cachedEntries.isNotEmpty() && manifestRev.isNotEmpty() && manifestRev == cachedRevision) {
                cachedAtMs = lockedNow
                return@withLock cachedEntries
            }

            val indexBody = lyricsGetLong(INDEX_URL)
            val index = indexBody?.let { runCatching { lyricsJson.decodeFromString<SongsIndex>(it) }.getOrNull() }
            if (index == null || index.songs.isEmpty()) {
                lastFailureMs = lockedNow
                return@withLock cachedEntries
            }

            val compiled = index.songs.mapNotNull { song ->
                val core = song.title.normalizeCore()
                if (core.isEmpty() || song.path.isBlank()) return@mapNotNull null
                val artistNorms = song.artists
                    .flatMap { NetEaseLyrics.extractArtistTokens(it) + it }
                    .map { it.normalizeCore() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                val albumNorms = (listOf(song.album) + song.albums)
                    .map { it.normalizeCore() }
                    .filter { it.length >= 3 }
                    .distinct()
                IndexEntry(
                    song = song,
                    normTitleCore = core,
                    romajiTitleCore = TrackMatcher.romajiOf(core),
                    normArtists = artistNorms,
                    romajiArtists = artistNorms.map { TrackMatcher.romajiOf(it) }.filter { it.length >= 2 },
                    normAlbums = albumNorms,
                )
            }
            cachedEntries = compiled
            cachedRevision = index.revision.ifBlank { manifestRev }
            cachedAtMs = lockedNow
            lastFailureMs = 0L
            compiled
        }
    }

    internal fun findBestMatches(
        entries: List<IndexEntry>,
        targetTitle: String,
        artistTokens: List<String>,
        album: String?,
    ): List<IndexEntry> {
        if (entries.isEmpty()) return emptyList()
        val normTargetCore = targetTitle.normalizeCore()
        if (normTargetCore.isEmpty()) return emptyList()
        val romajiTargetCore = TrackMatcher.romajiOf(normTargetCore)
        val targetIsCoverOrVariant = COVER_OR_VARIANT_MARKERS.containsMatchIn(targetTitle)
        val normAlbum = album?.normalizeCore().orEmpty()
        val normArtistTokens = artistTokens.map { it.normalizeCore() }.filter { it.isNotEmpty() }

        return entries.mapNotNull { entry ->
            if (!targetIsCoverOrVariant &&
                COVER_OR_VARIANT_MARKERS.containsMatchIn(
                    entry.song.title + " " + entry.song.artists.joinToString(" "),
                )
            ) {
                return@mapNotNull null
            }

            val titleExact = entry.normTitleCore == normTargetCore
            val titleRomaji = !titleExact && romajiTargetCore.isNotEmpty() &&
                romajiTargetCore == entry.romajiTitleCore
            val titleContained = !titleExact && !titleRomaji &&
                normTargetCore.length >= 4 && entry.normTitleCore.length >= 4 &&
                (entry.normTitleCore.contains(normTargetCore) || normTargetCore.contains(entry.normTitleCore))
            if (!titleExact && !titleRomaji && !titleContained) return@mapNotNull null

            if (!TrackMatcher.areEditionsCompatible(targetTitle, entry.song.title)) {
                return@mapNotNull null
            }

            val artistExact = normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                val tr = TrackMatcher.romajiOf(t)
                entry.normArtists.any { it == t } ||
                    (tr.length >= 2 && entry.romajiArtists.any { it == tr }) ||
                    entry.song.artists.any { raw -> TrackMatcher.sharesArtist(t, raw) }
            }
            val artistPartial = !artistExact && normArtistTokens.isNotEmpty() && normArtistTokens.any { t ->
                t.length >= 2 && entry.normArtists.any { ct -> ct.length >= 2 && (ct.contains(t) || t.contains(ct)) }
            }
            val albumMatches = normAlbum.length >= 3 && entry.normAlbums.any { ca ->
                ca.contains(normAlbum) || normAlbum.contains(ca)
            }

            val hasIdentity = artistExact || artistPartial || albumMatches ||
                (normArtistTokens.isEmpty() && titleExact)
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
            if (albumMatches) score += 15
            entry to score
        }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    internal fun compileEntry(song: IndexSong): IndexEntry? {
        val core = song.title.normalizeCore()
        if (core.isEmpty() || song.path.isBlank()) return null
        val artistNorms = song.artists
            .flatMap { NetEaseLyrics.extractArtistTokens(it) + it }
            .map { it.normalizeCore() }
            .filter { it.isNotEmpty() }
            .distinct()
        val albumNorms = (listOf(song.album) + song.albums)
            .map { it.normalizeCore() }
            .filter { it.length >= 3 }
            .distinct()
        return IndexEntry(
            song = song,
            normTitleCore = core,
            romajiTitleCore = TrackMatcher.romajiOf(core),
            normArtists = artistNorms,
            romajiArtists = artistNorms.map { TrackMatcher.romajiOf(it) }.filter { it.length >= 2 },
            normAlbums = albumNorms,
        )
    }

    private fun String.normalizeCore(): String =
        Normalizer.normalize(this, Normalizer.Form.NFKC)
            .replace(Regex("""[(（\[【「『].*?[)）\]】」』]"""), " ")
            .lowercase()
            .replace(Regex("""[\s!！?？,、.&＆/／・×~〜\-ー'"`’”♣♠♥♦♪♫★☆]+"""), "")

    @Serializable
    private data class Manifest(
        val revision: String = "",
    )

    @Serializable
    private data class SongsIndex(
        val revision: String = "",
        val songs: List<IndexSong> = emptyList(),
    )

    @Serializable
    internal data class IndexSong(
        val id: String = "",
        val title: String = "",
        val artists: List<String> = emptyList(),
        val album: String = "",
        val albums: List<String> = emptyList(),
        val path: String = "",
    )

    internal data class IndexEntry(
        val song: IndexSong,
        val normTitleCore: String,
        val romajiTitleCore: String,
        val normArtists: List<String>,
        val romajiArtists: List<String>,
        val normAlbums: List<String>,
    )
}
