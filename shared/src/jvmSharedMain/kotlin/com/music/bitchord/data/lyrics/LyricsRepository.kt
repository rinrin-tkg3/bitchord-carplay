package com.music.bitchord.data.lyrics

import com.music.bitchord.data.ai.SmartMatchVerifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the player gets its lyrics.
 *
 * Sources tried in [order] — the user's own priority list in Settings,
 * defaulting to [LyricsSource.offered]; a [hidden][LyricsSource.hidden] one is
 * never asked, whatever the saved settings say.
 *
 * To avoid wasting mobile/Wi-Fi data and hammering 17 endpoints on every track:
 *  - Completed track lookups and per-provider hits are cached in memory (LRU),
 *    so replays and UI/service re-queries cost 0 network bytes.
 *  - Concurrent lookups for the same track/settings (e.g. `MainViewModel` and
 *    `PlaybackService` asking simultaneously) coalesce onto one in-flight call.
 *  - Providers run in small prioritized batches ([BATCH_SIZE]) rather than
 *    launching all 17 providers at once: as soon as a high-priority batch yields
 *    a winning synced result, lower-priority providers are never contacted.
 */
object LyricsRepository {

    /** Lyrics, and which source they turned out to come from. */
    data class Result(val source: LyricsSource, val lines: List<LyricLine>)

    /** Number of providers raced concurrently per priority stage. */
    internal const val BATCH_SIZE = 3

    private val ISRC_CONSUMERS = setOf(
        LyricsSource.LRC_RED,
        LyricsSource.LYRICS_PLUS,
        LyricsSource.BINI_LYRICS,
    )

    private data class LookupKey(
        val videoId: String,
        val sequence: List<LyricsSource>,
        val prioritizeSyllableSync: Boolean,
    )

    private data class ProviderKey(
        val videoId: String,
        val source: LyricsSource,
    )

    private class CachedLookup(val result: Result?)

    private const val LOOKUP_CACHE_ENTRIES = 64
    private const val PROVIDER_CACHE_ENTRIES = 128

    private val lookupCache: MutableMap<LookupKey, CachedLookup> = Collections.synchronizedMap(
        object : LinkedHashMap<LookupKey, CachedLookup>(LOOKUP_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<LookupKey, CachedLookup>) =
                size > LOOKUP_CACHE_ENTRIES
        },
    )

    private val providerCache: MutableMap<ProviderKey, CachedLookup> = Collections.synchronizedMap(
        object : LinkedHashMap<ProviderKey, CachedLookup>(PROVIDER_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ProviderKey, CachedLookup>) =
                size > PROVIDER_CACHE_ENTRIES
        },
    )

    private val inFlightLookups = ConcurrentHashMap<LookupKey, CompletableDeferred<Result?>>()

    internal fun clearCacheForTest() {
        lookupCache.clear()
        providerCache.clear()
        inFlightLookups.clear()
        isrcs.clear()
    }

    /** Evicts cached lookup and per-provider entries for [videoId] so an explicit refresh hits the network. */
    fun clearCacheForTrack(videoId: String) {
        if (videoId.isBlank()) return
        synchronized(lookupCache) {
            lookupCache.keys.removeAll { it.videoId == videoId }
        }
        synchronized(providerCache) {
            providerCache.keys.removeAll { it.videoId == videoId }
        }
        synchronized(recent) {
            recent.remove(videoId)
        }
    }

    suspend fun lyrics(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        sources: Set<LyricsSource> = LyricsSource.entries.toSet(),
        order: List<LyricsSource> = LyricsSource.entries,
        prioritizeSyllableSync: Boolean = false,
        isrc: String? = null,
        /** Called from the provider job itself, including for lazily-started providers. */
        onSourceStarted: ((LyricsSource) -> Unit)? = null,
        /**
         * Reports a completed provider attempt. A null result is a genuine miss;
         * a cancelled race loser is deliberately not reported as one.
         */
        onSourceResult: ((LyricsSource, Result?) -> Unit)? = null,
        /** Lets callers turn a cancelled race loser back into "not fetched". */
        onSourceCancelled: ((LyricsSource) -> Unit)? = null,
    ): Result? {
        // A hand-picked provider (one source) is the drawer's business, not
        // an answer another device should be handed for this track.
        if (sources.size <= 1) {
            return lookup(videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc, onSourceStarted, onSourceResult, onSourceCancelled)
        }
        val answer = kotlinx.coroutines.CompletableDeferred<Result?>()
        recent[videoId] = answer
        return try {
            lookup(videoId, title, artist, durationMs, album, sources, order, prioritizeSyllableSync, isrc, onSourceStarted, onSourceResult, onSourceCancelled)
                .also { answer.complete(it) }
        } catch (error: Throwable) {
            // Cancelled or failed: nothing to share, and a waiting device
            // should look elsewhere rather than be told "no lyrics".
            recent.remove(videoId, answer)
            answer.cancel()
            throw error
        }
    }

    /**
     * This track's automatic lookup, finished or still running, if one was
     * made recently: what BitChord Connect hands a paired computer, so the
     * same song is not looked up once per device. Null when nothing was
     * asked; the deferred is cancelled if the lookup it stands for was.
     */
    fun recent(videoId: String): kotlinx.coroutines.Deferred<Result?>? = recent[videoId]

    /** The last [SHARED] automatic lookups, by video id; see [recent]. */
    private const val SHARED = 30
    private val recent: MutableMap<String, kotlinx.coroutines.CompletableDeferred<Result?>> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, kotlinx.coroutines.CompletableDeferred<Result?>>(SHARED, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: Map.Entry<String, kotlinx.coroutines.CompletableDeferred<Result?>>,
                ) = size > SHARED
            },
        )

    private suspend fun lookup(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sources: Set<LyricsSource>,
        order: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
    ): Result? {
        val sequence = (order + LyricsSource.offered)
            .distinct()
            .filter { it in sources && !it.hidden }
        if (sequence.isEmpty()) return null

        val lookupKey = LookupKey(videoId, sequence, prioritizeSyllableSync)

        // Single-provider manual fetch path (from the provider switcher sheet).
        if (sequence.size == 1 && videoId.isNotBlank()) {
            val single = sequence.first()
            providerCache[ProviderKey(videoId, single)]?.let { cached ->
                onSourceResult?.invoke(single, cached.result)
                return cached.result
            }
        } else if (videoId.isNotBlank()) {
            lookupCache[lookupKey]?.let { cached ->
                cached.result?.let { onSourceResult?.invoke(it.source, it) }
                return cached.result
            }
            // Coalesce duplicate concurrent calls (e.g. MainViewModel + PlaybackService).
            val existing = inFlightLookups[lookupKey]
            if (existing != null) {
                val awaited = runCatching { existing.await() }
                if (awaited.isSuccess) {
                    val shared = awaited.getOrNull()
                    shared?.let { onSourceResult?.invoke(it.source, it) }
                    return shared
                }
                // Original owner was cancelled (e.g. caller scope cancelled); fall through if still active.
            }
        }

        val ownDeferred = if (videoId.isNotBlank() && sequence.size > 1) {
            CompletableDeferred<Result?>().also { created ->
                val raced = inFlightLookups.putIfAbsent(lookupKey, created)
                if (raced != null) {
                    val awaited = runCatching { raced.await() }
                    if (awaited.isSuccess) {
                        val shared = awaited.getOrNull()
                        shared?.let { onSourceResult?.invoke(it.source, it) }
                        return shared
                    }
                    inFlightLookups[lookupKey] = created
                }
            }
        } else {
            null
        }

        return try {
            val winner = runStagedLookup(
                videoId = videoId,
                title = title,
                artist = artist,
                durationMs = durationMs,
                album = album,
                sequence = sequence,
                prioritizeSyllableSync = prioritizeSyllableSync,
                isrc = isrc,
                onSourceStarted = onSourceStarted,
                onSourceResult = onSourceResult,
                onSourceCancelled = onSourceCancelled,
            )
            if (videoId.isNotBlank() && sequence.size > 1) {
                lookupCache[lookupKey] = CachedLookup(winner)
            }
            ownDeferred?.complete(winner)
            winner
        } catch (cancelled: CancellationException) {
            ownDeferred?.cancel(cancelled)
            throw cancelled
        } catch (err: Throwable) {
            ownDeferred?.completeExceptionally(err)
            throw err
        } finally {
            if (ownDeferred != null) {
                inFlightLookups.remove(lookupKey, ownDeferred)
            }
        }
    }

    private suspend fun runStagedLookup(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sequence: List<LyricsSource>,
        prioritizeSyllableSync: Boolean,
        isrc: String?,
        onSourceStarted: ((LyricsSource) -> Unit)?,
        onSourceResult: ((LyricsSource, Result?) -> Unit)?,
        onSourceCancelled: ((LyricsSource) -> Unit)?,
    ): Result? = coroutineScope {
        val searchTitle = title.forLyricsSearch()
        val searchArtist = artist.artistForLyricsSearch()

        val known = isrc?.takeIf { it.isNotBlank() } ?: isrcs[videoId]
        var recording: String? = known
        var hit: BiniLyrics.Hit? = null
        var identified = false

        val documents = SharedDocuments(this)
        val nonGenius = sequence.filter { it != LyricsSource.GENIUS }
        val includeGenius = LyricsSource.GENIUS in sequence
        val batches: List<List<LyricsSource>> = buildList {
            addAll(nonGenius.chunked(BATCH_SIZE))
            if (includeGenius) add(listOf(LyricsSource.GENIUS))
        }

        try {
            pickBatched(
                batches = batches,
                prioritizeSyllableSync = prioritizeSyllableSync,
                beforeBatch = { batch ->
                    if (!identified &&
                        recording == null &&
                        LyricsSource.BINI_LYRICS in sequence &&
                        batch.any { it in ISRC_CONSUMERS }
                    ) {
                        identified = true
                        hit = identify(videoId, searchTitle, searchArtist, durationMs, album, sequence)
                        recording = hit?.isrc?.takeIf { it.isNotBlank() }
                    }
                },
                launchSource = { source ->
                    async(Dispatchers.IO) {
                        if (videoId.isNotBlank()) {
                            providerCache[ProviderKey(videoId, source)]?.let { cached ->
                                onSourceResult?.invoke(source, cached.result)
                                return@async cached.result
                            }
                        }
                        onSourceStarted?.invoke(source)
                        try {
                            val found = fetch(
                                source,
                                videoId,
                                rawTitle = title,
                                rawArtist = artist,
                                title = searchTitle,
                                artist = searchArtist,
                                durationMs = durationMs,
                                album = album,
                                isrc = recording,
                                hit = hit,
                                get = documents::get,
                            )?.let { result(source, it) }
                            if (videoId.isNotBlank()) {
                                providerCache[ProviderKey(videoId, source)] = CachedLookup(found)
                            }
                            onSourceResult?.invoke(source, found)
                            found
                        } catch (cancelled: CancellationException) {
                            onSourceCancelled?.invoke(source)
                            throw cancelled
                        } catch (_: Exception) {
                            onSourceResult?.invoke(source, null)
                            null
                        }
                    }
                },
                verify = { candidate -> verifySelectedLyrics(candidate, title, artist, album, durationMs) },
            )
        } finally {
            documents.cancel()
        }
    }

    /**
     * Runs provider [batches] sequentially, racing only the providers inside the
     * current batch in parallel and cancelling losers as soon as a winning
     * result is accepted. Later batches are never started once a winner lands,
     * dramatically reducing unnecessary network requests.
     */
    internal suspend fun pickBatched(
        batches: List<List<LyricsSource>>,
        prioritizeSyllableSync: Boolean,
        beforeBatch: suspend (List<LyricsSource>) -> Unit = {},
        launchSource: CoroutineScope.(LyricsSource) -> Deferred<Result?>,
        verify: suspend (Result) -> Boolean = { true },
    ): Result? {
        var lineSynced: Result? = null
        var plain: Result? = null

        for (batch in batches) {
            // Skip Genius completely if any higher-priority source already answered.
            if (batch.size == 1 && batch.first() == LyricsSource.GENIUS && (lineSynced ?: plain) != null) {
                continue
            }
            beforeBatch(batch)

            val winner: Result? = coroutineScope {
                val racing = batch.map { source -> source to launchSource(source) }
                try {
                    for ((source, job) in racing) {
                        if ((lineSynced ?: plain) != null && source == LyricsSource.GENIUS) continue
                        val found = runCatching { job.await() }.getOrNull() ?: continue
                        if (found.lines.any { it.isWordSynced }) {
                            if (verify(found)) return@coroutineScope found
                            continue
                        }
                        if (found.lines.any { it.timeMs > 0 }) {
                            if (!prioritizeSyllableSync) {
                                if (verify(found)) return@coroutineScope found
                                continue
                            }
                            if (lineSynced == null && verify(found)) lineSynced = found
                        } else if (plain == null && verify(found)) {
                            plain = found
                        }
                    }
                    null
                } finally {
                    racing.forEach { it.second.cancel() }
                }
            }
            if (winner != null) return winner
        }
        return lineSynced ?: plain
    }

    /**
     * Runs the built-in LLM content check on ONLY the winning lyrics candidate (max 1 call
     * per track instead of once per parallel provider), conserving mobile data and API quota.
     */
    private suspend fun verifySelectedLyrics(
        candidate: Result,
        rawTitle: String,
        rawArtist: String,
        album: String?,
        durationMs: Long,
    ): Boolean {
        val skipLlmCheck = candidate.source == LyricsSource.YOUTUBE_MUSIC ||
            candidate.source == LyricsSource.YOUTUBE_TRANSCRIPT ||
            candidate.source == LyricsSource.PETIT_LYRICS ||
            candidate.source == LyricsSource.NETEASE ||
            candidate.source == LyricsSource.AMLL ||
            candidate.source == LyricsSource.RMM_REVIVAL ||
            candidate.source == LyricsSource.KUGOU ||
            candidate.source == LyricsSource.KUWO ||
            candidate.source == LyricsSource.LUNA_BEAT ||
            candidate.source == LyricsSource.GENIE
        if (skipLlmCheck || !SmartMatchVerifier.isConfigured()) return true
        val verdict = SmartMatchVerifier.verifyLyricsBelongToTrack(
            title = rawTitle,
            artist = rawArtist,
            album = album,
            durationMs = durationMs,
            sourceName = candidate.source.label,
            lines = candidate.lines,
        )
        return verdict == null || verdict.matches || verdict.confidence < 0.75
    }

    /**
     * The first word-synced result in [racing] order; failing that, the first
     * line-synced one; failing that, the first plain one. Without
     * [prioritizeSyllableSync], the first timed result wins outright.
     *
     * Plain and line-synced are kept apart: a plain result that happened to
     * arrive first must not shadow a line-synced one further down the order.
     */
    internal suspend fun pick(
        racing: List<Pair<LyricsSource, suspend () -> Result?>>,
        prioritizeSyllableSync: Boolean,
        verify: suspend (Result) -> Boolean = { true },
    ): Result? {
        var lineSynced: Result? = null
        var plain: Result? = null
        for ((source, await) in racing) {
            // If we already found a line-synced or better result, skip Genius completely
            if ((lineSynced ?: plain) != null && source == LyricsSource.GENIUS) continue

            val found = runCatching { await() }.getOrNull() ?: continue
            if (found.lines.any { it.isWordSynced }) {
                if (verify(found)) return found
                continue
            }
            if (found.lines.any { it.timeMs > 0 }) {
                if (!prioritizeSyllableSync) {
                    if (verify(found)) return found
                    continue
                }
                if (lineSynced == null && verify(found)) lineSynced = found
            } else if (plain == null && verify(found)) {
                plain = found
            }
        }
        return lineSynced ?: plain
    }

    private suspend fun fetch(
        source: LyricsSource,
        videoId: String,
        rawTitle: String,
        rawArtist: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        isrc: String?,
        /** What [identify] already found, where it ran; saves a second search. */
        hit: BiniLyrics.Hit?,
        /** Fetches a document once per lookup, however many sources want it. */
        get: suspend (String) -> String?,
    ): List<LyricLine>? {
        val found = when (source) {
            LyricsSource.PETIT_LYRICS -> PetitLyrics.lyrics(rawTitle, rawArtist, durationMs, album)
            LyricsSource.NETEASE -> NetEaseLyrics.lyrics(rawTitle, rawArtist, durationMs, album)
            LyricsSource.AMLL -> AmllLyrics.lyrics(rawTitle, rawArtist, durationMs, album, isrc)
            LyricsSource.RMM_REVIVAL -> RmmRevivalLyrics.lyrics(rawTitle, rawArtist, durationMs, album, isrc)
            LyricsSource.LRC_RED -> LrcRed.lyrics(title, artist, durationMs, isrc, get)
            LyricsSource.BETTER_LYRICS -> BetterLyrics.lyrics(title, artist, durationMs, album)
            LyricsSource.BETTER_LYRICS_PORTATO -> BetterLyrics.portato(title, artist, durationMs, album)
            LyricsSource.KUWO -> KuWoLyrics.lyrics(rawTitle, rawArtist, durationMs, album)
            LyricsSource.LUNA_BEAT -> LunaBeatLyrics.lyrics(rawTitle, rawArtist, durationMs, album)
            LyricsSource.LYRICS_PLUS -> LyricsPlus.lyrics(title, artist, durationMs, album, isrc)
            LyricsSource.BINI_LYRICS ->
                (hit?.let { BiniLyrics.lyricsFor(it, get) }
                    ?: BiniLyrics.lyrics(title, artist, durationMs, album, isrc, get))
                    ?.also { remember(videoId, it.isrc) }
                    ?.lines
            LyricsSource.UNISON -> Unison.lyrics(title, artist, durationMs, album)
            LyricsSource.GENIE -> GenieLyrics.lyrics(rawTitle, rawArtist, durationMs, album)
            LyricsSource.SIMP_MUSIC -> SimpMusicLyrics.lyrics(videoId, durationMs)
            LyricsSource.YOUTUBE_TRANSCRIPT -> YouTubeTranscriptLyrics.lyrics(videoId)
            LyricsSource.YOUTUBE_MUSIC -> YouTubeMusicLyrics.lyrics(videoId)
            LyricsSource.LRCLIB -> LrcLib.lyrics(title, artist, durationMs)
            LyricsSource.MUSIXMATCH -> Musixmatch.lyrics(title, artist, durationMs)
            LyricsSource.PAXSENIX -> PaxSenix.lyrics(title, artist, durationMs, album)
            LyricsSource.PAXSENIX_SPOTIFY -> PaxSenix.spotifyLyrics(title, artist, durationMs)
            LyricsSource.PAXSENIX_MUSIXMATCH -> PaxSenix.musixmatchLyrics(title, artist, durationMs)
            LyricsSource.KUGOU -> KuGou.lyrics(rawTitle, rawArtist, durationMs, album)
            LyricsSource.MEGALOBIZ -> Megalobiz.lyrics(title, artist)
            LyricsSource.GENIUS -> Genius.lyrics(title, artist)
        }
        // Reject instrumental-only notices, garbled/binary payloads (such as LSD),
        // and extreme timestamp-vs-duration mismatches across all providers.
        return found
            ?.takeUnless(KuGou::isInstrumentalNotice)
            ?.takeIf { LyricsSanity.isValidLines(it, durationMs) }
    }

    /**
     * Whichever source won, its lines get the same last pass: the answering
     * vocal split off the lead so it can be drawn under it. Done here rather
     * than in each parser because most of them write it as a bracket and only
     * [TtmlLyrics] knows it structurally — [withBackgroundVocals] leaves that
     * one's own split alone.
     */
    private fun result(source: LyricsSource, lines: List<LyricLine>) =
        Result(source, lines.withBackgroundVocals())

    /**
     * Longest the lookup will wait to find out which recording this is.
     */
    private const val IDENTIFY_TIMEOUT_MS = 2_500L

    private suspend fun identify(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        sequence: List<LyricsSource>,
    ): BiniLyrics.Hit? {
        if (LyricsSource.BINI_LYRICS !in sequence) return null
        val hit = withTimeoutOrNull(IDENTIFY_TIMEOUT_MS) {
            runCatching { BiniLyrics.identify(title, artist, durationMs, album) }.getOrNull()
        }
        if (hit == null) return null
        remember(videoId, hit.isrc)
        return hit
    }

    /** How many recordings to keep in hand; see [isrcs]. */
    private const val REMEMBERED = 100

    private val isrcs: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(REMEMBERED, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > REMEMBERED
        },
    )

    private fun remember(videoId: String, isrc: String?) {
        if (isrc.isNullOrBlank() || videoId.isEmpty()) return
        isrcs.put(videoId, isrc)
    }

    private class SharedDocuments(private val scope: CoroutineScope) {
        private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

        suspend fun get(url: String): String? =
            inFlight.computeIfAbsent(url) { scope.async(Dispatchers.IO) { lyricsGet(url) } }.await()

        fun cancel() = inFlight.values.forEach { it.cancel() }
    }
}
