package com.music.bitchord.data.lyrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * Identifies which [LyricsSource] produced the embedded lyrics of a previously
 * downloaded song that predates `[by:<source>]` tagging and
 * `SavedSongMetadata.lyricsSource`.
 *
 * Once identified, the caller persists the provider label in `Downloads` so
 * the lookup happens at most once per legacy download and works 100% offline
 * on every play afterwards.
 */
object EmbeddedLyricsSourceMatcher {

    /** Immediate stop threshold: text, sync style, and timestamps all agree strongly. */
    internal const val EXACT_MATCH_THRESHOLD = 0.85

    /** Minimum confidence required to attribute embedded lyrics to a provider. */
    internal const val ACCEPT_MATCH_THRESHOLD = 0.55

    /** Maximum number of providers queried in one legacy backfill pass (keeps data usage tiny). */
    private const val MAX_CANDIDATE_SOURCES = 9
    private const val BATCH_SIZE = 3
    private const val LOOKUP_TIMEOUT_MS = 12_000L

    data class Identification(
        val matched: LyricsRepository.Result?,
        val anyProviderResponded: Boolean,
    )

    /**
     * Queries prioritized providers and returns the best match for [embedded],
     * or null inside [Identification.matched] if no provider matches with
     * sufficient confidence (or the device is offline).
     */
    suspend fun identifySource(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String?,
        embedded: List<LyricLine>,
        enabledSources: Set<LyricsSource>,
        preferredOrder: List<LyricsSource>,
        onSourceResult: ((LyricsSource, LyricsRepository.Result?) -> Unit)? = null,
    ): Identification {
        if (embedded.none { it.text.isNotBlank() }) {
            return Identification(matched = null, anyProviderResponded = false)
        }
        val embeddedHasWordSync = embedded.any { it.words.isNotEmpty() }
        val orderedPool = (preferredOrder + LyricsSource.offered)
            .distinct()
            .filter { !it.hidden }
        val prioritized = buildList {
            // Try user-enabled sources first in their saved order, then other offered sources
            // in case the user changed settings after downloading the track.
            addAll(orderedPool.filter { it in enabledSources })
            addAll(orderedPool.filter { it !in enabledSources })
        }.let { list ->
            // Word-synced embedded lyrics can only come from word-synced providers.
            if (embeddedHasWordSync) list.filter { it.wordSynced } else list
        }.take(MAX_CANDIDATE_SOURCES)

        if (prioritized.isEmpty()) {
            return Identification(matched = null, anyProviderResponded = false)
        }

        var bestResult: LyricsRepository.Result? = null
        var bestScore = 0.0
        var anyResponded = false
        val seen = mutableSetOf<LyricsSource>()

        val result = withTimeoutOrNull(LOOKUP_TIMEOUT_MS) {
            for (batch in prioritized.chunked(BATCH_SIZE)) {
                val batchCandidates = mutableListOf<LyricsRepository.Result>()
                val winner = try {
                    LyricsRepository.lyrics(
                        videoId = videoId,
                        title = title,
                        artist = artist,
                        durationMs = durationMs,
                        album = album,
                        sources = batch.toSet(),
                        order = batch,
                        prioritizeSyllableSync = embeddedHasWordSync,
                        onSourceResult = { src, res ->
                            if (res != null) {
                                anyResponded = true
                                synchronized(batchCandidates) {
                                    if (seen.add(src)) batchCandidates += res
                                }
                                onSourceResult?.invoke(src, res)
                            }
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (winner != null) {
                    anyResponded = true
                    synchronized(batchCandidates) {
                        if (seen.add(winner.source)) batchCandidates += winner
                    }
                }

                val evaluated = synchronized(batchCandidates) { batchCandidates.toList() }
                for (candidate in evaluated) {
                    val s = score(embedded, candidate.lines)
                    if (s > bestScore) {
                        bestScore = s
                        bestResult = candidate
                    }
                }
                if (bestScore >= EXACT_MATCH_THRESHOLD) {
                    break
                }
            }
            bestResult?.takeIf { bestScore >= ACCEPT_MATCH_THRESHOLD }
        }

        return Identification(
            matched = result ?: bestResult?.takeIf { bestScore >= ACCEPT_MATCH_THRESHOLD },
            anyProviderResponded = anyResponded,
        )
    }

    /** Picks the best matching provider from already-fetched [candidates], with zero network I/O. */
    fun bestMatchAmong(
        embedded: List<LyricLine>,
        candidates: Collection<LyricsRepository.Result>,
    ): LyricsRepository.Result? {
        var best: LyricsRepository.Result? = null
        var bestScore = 0.0
        for (candidate in candidates) {
            val s = score(embedded, candidate.lines)
            if (s > bestScore) {
                bestScore = s
                best = candidate
            }
        }
        return best?.takeIf { bestScore >= ACCEPT_MATCH_THRESHOLD }
    }

    /**
     * Similarity score in `0.0..1.0` measuring how likely [candidate] came from
     * the same lyrics provider as [embedded].
     */
    internal fun score(embedded: List<LyricLine>, candidate: List<LyricLine>): Double {
        val embLines = embedded.mapNotNull { line ->
            normalize(line.text)?.let { norm -> line to norm }
        }
        val candLines = candidate.mapNotNull { line ->
            normalize(line.text)?.let { norm -> line to norm }
        }
        if (embLines.isEmpty() || candLines.isEmpty()) return 0.0

        val embHasWordSync = embedded.any { it.words.isNotEmpty() }
        val candHasWordSync = candidate.any { it.words.isNotEmpty() }
        // Word timestamps written into BITCHORD_LYRICS could not have come from a plain/line-only result.
        if (embHasWordSync && !candHasWordSync) return 0.0

        val textSim = multisetOverlap(embLines.map { it.second }, candLines.map { it.second })
        if (textSim < 0.45) return 0.0

        val embSynced = EmbeddedLyrics.isSynced(embedded)
        val candSynced = EmbeddedLyrics.isSynced(candidate)
        if (!embSynced) {
            // Plain embedded lyrics: rely on text match, mildly prefer unsynced/close match.
            return if (textSim >= 0.70) textSim else 0.0
        }
        if (!candSynced) return 0.0

        val timingSim = timingAgreement(embLines, candLines)
        var combined = 0.55 * textSim + 0.45 * timingSim
        if (embHasWordSync && candHasWordSync) {
            combined = (combined + 0.05).coerceAtMost(1.0)
        } else if (!embHasWordSync && candHasWordSync) {
            combined = (combined - 0.18).coerceAtLeast(0.0)
        }
        return combined.coerceIn(0.0, 1.0)
    }

    private fun multisetOverlap(a: List<String>, b: List<String>): Double {
        val counts = HashMap<String, Int>(b.size)
        for (item in b) {
            counts[item] = (counts[item] ?: 0) + 1
        }
        var matched = 0
        for (item in a) {
            val remaining = counts[item] ?: 0
            if (remaining > 0) {
                matched++
                counts[item] = remaining - 1
            }
        }
        val denom = maxOf(a.size, b.size)
        return if (denom == 0) 0.0 else matched.toDouble() / denom.toDouble()
    }

    private fun timingAgreement(
        embLines: List<Pair<LyricLine, String>>,
        candLines: List<Pair<LyricLine, String>>,
    ): Double {
        // Index candidate timestamps by normalized text so repeated choruses match their nearest stamp.
        val candTimesByText = HashMap<String, MutableList<Long>>(candLines.size)
        for ((line, norm) in candLines) {
            candTimesByText.getOrPut(norm) { mutableListOf() }.add(line.timeMs)
        }
        var compared = 0
        var scoreSum = 0.0
        for ((line, norm) in embLines) {
            val times = candTimesByText[norm] ?: continue
            val minDelta = times.minOf { abs(it - line.timeMs) }
            compared++
            scoreSum += when {
                minDelta <= 600L -> 1.0
                minDelta <= 1_500L -> 0.75
                minDelta <= 3_000L -> 0.35
                else -> 0.0
            }
            if (compared >= 24) break
        }
        return if (compared == 0) 0.0 else scoreSum / compared.toDouble()
    }

    internal fun normalize(text: String): String? {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
        }
        return sb.toString().takeIf { it.isNotEmpty() }
    }

    /** Rough track duration estimate when ExoPlayer has not reported duration yet. */
    internal fun estimateDurationMs(lines: List<LyricLine>): Long {
        val lastMs = lines.maxOfOrNull { maxOf(it.endMs, it.timeMs) } ?: 0L
        return if (lastMs > 0L) lastMs + 15_000L else 0L
    }
}
