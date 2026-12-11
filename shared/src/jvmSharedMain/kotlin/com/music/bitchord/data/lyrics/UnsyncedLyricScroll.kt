package com.music.bitchord.data.lyrics

import kotlin.math.abs
import kotlin.math.exp

/**
 * Current and upcoming lyric lines for compact live surfaces (home screen widgets
 * and unsynced lyrics estimation).
 */
data class LiveLyricPreview(
    val current: String,
    val next: String = "",
    val isSynced: Boolean = true,
    val isInstrumental: Boolean = false,
)

/**
 * A timestamp anchor produced by listening to the playing audio and matching
 * approximate vocal transcription against an unsynced track's lyric lines.
 */
data class UnsyncedLyricAnchor(
    val lineIndex: Int,
    val positionMs: Long,
    val confidence: Float = 0.7f,
)

/** Result of matching transcribed vocal text against an unsynced lyrics list. */
data class MatchedLyricResult(
    val lineIndex: Int,
    val confidence: Float,
)

/** Whether [lines] carries real per-line timestamps rather than plain text. */
fun isLyricsSynced(lines: List<LyricLine>): Boolean = lines.any { it.timeMs > 0L }

/** Whether [line] contains singable lyrics (excluding blank gaps and Genius section headers). */
fun isSingableLyricLine(line: LyricLine): Boolean {
    val trimmed = line.text.trim()
    return trimmed.isNotEmpty() && !isGeniusSectionHeader(trimmed)
}

/**
 * Parses a display duration string like `"3:42"` or `"1:02:15"` into milliseconds.
 * Returns `0L` when absent or unparseable.
 */
fun parseDurationTextMs(durationText: String?): Long {
    val raw = durationText?.trim().orEmpty()
    if (raw.isEmpty()) return 0L
    val parts = raw.split(':').map { it.trim().toLongOrNull() ?: return 0L }
    val seconds = when (parts.size) {
        2 -> parts[0] * 60L + parts[1]
        3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
        else -> return 0L
    }
    return (seconds * 1_000L).coerceAtLeast(0L)
}

/**
 * Estimates which line in an unsynced [lines] list is roughly being sung at
 * [positionMs] within a track of length [durationMs], without audio anchors.
 */
fun estimateUnsyncedLineIndex(
    lines: List<LyricLine>,
    positionMs: Long,
    durationMs: Long,
): Int {
    if (lines.isEmpty() || durationMs <= 0L) return -1

    val firstSingable = lines.indexOfFirst(::isSingableLyricLine)
    if (firstSingable < 0) return -1
    val lastSingable = lines.indexOfLast(::isSingableLyricLine)
    if (firstSingable == lastSingable) return firstSingable

    val (vocalStartMs, vocalEndMs) = vocalWindowMs(durationMs)
    if (positionMs <= vocalStartMs) return firstSingable
    if (positionMs >= vocalEndMs) return lastSingable

    return interpolateLineByWeight(
        lines = lines,
        fromIndex = firstSingable,
        toIndex = lastSingable,
        fraction = (positionMs - vocalStartMs).toDouble() / (vocalEndMs - vocalStartMs).toDouble(),
    )
}

/**
 * Advances [fromIndex] forward (`delta > 0`) or backward (`delta < 0`) by [delta]
 * singable lyric lines, skipping blank spacers and Genius section headers.
 * Returns `-1` when [lines] contains no singable rows.
 */
fun advanceSingableLines(
    lines: List<LyricLine>,
    fromIndex: Int,
    delta: Int,
): Int {
    if (lines.isEmpty()) return -1
    val firstSingable = lines.indexOfFirst(::isSingableLyricLine)
    if (firstSingable < 0) return -1
    val lastSingable = lines.indexOfLast(::isSingableLyricLine)
    var current = snapToSingable(lines, fromIndex, firstSingable, lastSingable)
    if (delta == 0) return current
    val step = if (delta > 0) 1 else -1
    var remaining = abs(delta)
    var idx = current + step
    while (idx in firstSingable..lastSingable && remaining > 0) {
        if (isSingableLyricLine(lines[idx])) {
            current = idx
            remaining--
        }
        idx += step
    }
    return current
}

/**
 * Estimates the active unsynced line using audio-transcribed [anchors] when
 * available, smoothly interpolating between confirmed anchors and extrapolating
 * gently forward from the most recent recognized verse. Falls back to
 * [estimateUnsyncedLineIndex] when [anchors] is empty.
 *
 * [leadMs] shifts evaluation proactively forward so scrolling surfaces stay
 * ahead of vocal onset instead of lagging behind.
 */
fun estimateUnsyncedLineIndexWithAnchors(
    lines: List<LyricLine>,
    positionMs: Long,
    durationMs: Long,
    anchors: List<UnsyncedLyricAnchor>,
    leadMs: Long = 0L,
): Int {
    if (lines.isEmpty()) return -1
    val effectivePosMs = (positionMs + leadMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    if (anchors.isEmpty()) return estimateUnsyncedLineIndex(lines, effectivePosMs, durationMs)

    val firstSingable = lines.indexOfFirst(::isSingableLyricLine)
    if (firstSingable < 0) return -1
    val lastSingable = lines.indexOfLast(::isSingableLyricLine)
    if (firstSingable == lastSingable) return firstSingable

    val valid = anchors
        .filter { it.lineIndex in firstSingable..lastSingable && it.positionMs >= 0L }
        .sortedBy { it.positionMs }
    if (valid.isEmpty()) return estimateUnsyncedLineIndex(lines, effectivePosMs, durationMs)

    val before = valid.lastOrNull { it.positionMs <= effectivePosMs }
    val after = valid.firstOrNull { it.positionMs > effectivePosMs }

    val (_, vocalEndMs) = if (durationMs > 0L) {
        vocalWindowMs(durationMs)
    } else {
        0L to (valid.last().positionMs + 60_000L)
    }
    val vocalStartMs = if (durationMs > 0L) vocalWindowMs(durationMs).first else 0L

    return when {
        before != null && after != null -> {
            if (after.lineIndex <= before.lineIndex) {
                snapToSingable(lines, before.lineIndex, firstSingable, lastSingable)
            } else {
                val span = (after.positionMs - before.positionMs).coerceAtLeast(1L)
                val fraction = (effectivePosMs - before.positionMs).toDouble() / span.toDouble()
                interpolateLineByWeight(lines, before.lineIndex, after.lineIndex, fraction)
            }
        }
        before != null -> {
            val elapsedMs = (effectivePosMs - before.positionMs).coerceAtLeast(0L)
            if (elapsedMs <= 0L || before.lineIndex >= lastSingable) {
                snapToSingable(lines, before.lineIndex, firstSingable, lastSingable)
            } else {
                // Estimate forward pace from remaining vocal duration, bounded so short
                // remaining time or long trailing outros don't race or freeze.
                val remainingSingable = countSingableLines(lines, before.lineIndex, lastSingable)
                    .coerceAtLeast(1)
                val naturalDurationMs = (vocalEndMs - before.positionMs)
                    .coerceIn(remainingSingable * 1_600L, remainingSingable * 5_200L)
                    .coerceAtLeast(2_000L)
                val fraction = (elapsedMs.toDouble() / naturalDurationMs.toDouble()).coerceIn(0.0, 1.0)
                interpolateLineByWeight(lines, before.lineIndex, lastSingable, fraction)
            }
        }
        after != null -> {
            if (effectivePosMs <= vocalStartMs || after.lineIndex <= firstSingable) {
                firstSingable
            } else {
                val span = (after.positionMs - vocalStartMs).coerceAtLeast(1L)
                val fraction = ((effectivePosMs - vocalStartMs).toDouble() / span.toDouble()).coerceIn(0.0, 1.0)
                interpolateLineByWeight(lines, firstSingable, after.lineIndex, fraction)
            }
        }
        else -> estimateUnsyncedLineIndex(lines, effectivePosMs, durationMs)
    }
}

/**
 * Merges a newly discovered [added] anchor into [existing], keeping timestamps
 * strictly sorted and removing older nearby or non-monotonic conflicting anchors.
 */
fun mergeUnsyncedAnchors(
    existing: List<UnsyncedLyricAnchor>,
    added: UnsyncedLyricAnchor,
): List<UnsyncedLyricAnchor> {
    // Drop older anchors within ±4 seconds of the new one, or any older anchor that
    // contradicts monotonicity relative to the freshly heard position.
    val filtered = existing.filter { old ->
        val tooClose = abs(old.positionMs - added.positionMs) < 4_000L
        val conflictsOrder = (old.positionMs < added.positionMs && old.lineIndex > added.lineIndex) ||
            (old.positionMs > added.positionMs && old.lineIndex < added.lineIndex)
        !tooClose && !conflictsOrder
    }
    return (filtered + added).sortedBy { it.positionMs }
}

/**
 * Normalizes Japanese and Latin lyrics for approximate vocal transcription matching:
 * folds Katakana -> Hiragana, full-width ASCII -> half-width, lowercases, and strips
 * punctuation and whitespace.
 */
fun normalizeLyricForMatch(text: String): String {
    if (text.isBlank()) return ""
    val sb = StringBuilder(text.length)
    for (ch in text) {
        val normalized = when {
            ch in '\u30A1'..'\u30F6' -> (ch.code - 0x60).toChar() // Katakana -> Hiragana
            ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar().lowercaseChar() // Full-width ASCII
            ch in 'A'..'Z' -> ch.lowercaseChar()
            ch in 'a'..'z' || ch in '0'..'9' -> ch
            ch in '\u3041'..'\u3096' -> ch // Hiragana
            ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' -> ch // CJK Ideographs
            ch in '\uAC00'..'\uD7AF' -> ch // Hangul
            else -> continue
        }
        sb.append(normalized)
    }
    return sb.toString()
}

/**
 * Fuzzy-matches transcribed vocals ([heardText]) and/or an AI-suggested line index
 * ([suggestedIndex]) against unsynced [lines], using [expectedLineIndex] as a gentle
 * tie-breaker so repeated choruses lock onto the right occurrence.
 */
fun matchTranscribedTextToLyricLine(
    lines: List<LyricLine>,
    heardText: String,
    suggestedIndex: Int?,
    expectedLineIndex: Int,
): MatchedLyricResult? {
    if (lines.isEmpty()) return null
    val singableIndices = lines.indices.filter { isSingableLyricLine(lines[it]) }
    if (singableIndices.isEmpty()) return null

    val heardNorm = normalizeLyricForMatch(heardText)
    val validSuggestion = suggestedIndex?.takeIf { it in lines.indices && isSingableLyricLine(lines[it]) }

    // If transcription text is empty/very short, trust a high-signal explicit suggestion only.
    if (heardNorm.length < 3) {
        return validSuggestion?.let { MatchedLyricResult(it, confidence = 0.58f) }
    }

    val heardBigrams = charBigrams(heardNorm)
    val normByIdx = HashMap<Int, String>(singableIndices.size)
    for (idx in singableIndices) {
        normByIdx[idx] = normalizeLyricForMatch(lines[idx].text)
    }

    var bestIdx = -1
    var bestScore = 0.0
    var bestTextScore = 0.0

    for (pos in singableIndices.indices) {
        val idx = singableIndices[pos]
        val lineNorm = normByIdx[idx].orEmpty()
        if (lineNorm.isEmpty()) continue

        // Compare against this line alone AND the 2-line boundary (previous + current),
        // because a 6-second clip often spans the end of the previous line into this line.
        val singleScore = textRecallScore(heardNorm, heardBigrams, lineNorm)
        val joinedScore = if (pos > 0) {
            val prevNorm = normByIdx[singableIndices[pos - 1]].orEmpty()
            if (prevNorm.isNotEmpty()) {
                textRecallScore(heardNorm, heardBigrams, prevNorm + lineNorm) * 0.94
            } else {
                0.0
            }
        } else {
            0.0
        }
        val textScore = maxOf(singleScore, joinedScore)

        val suggestionBonus = when {
            validSuggestion == null -> 0.0
            idx == validSuggestion -> 0.30
            abs(idx - validSuggestion) == 1 -> 0.14
            else -> 0.0
        }
        val proximityBonus = if (expectedLineIndex >= 0) {
            0.09 * exp(-abs(idx - expectedLineIndex).toDouble() / 12.0)
        } else {
            0.0
        }
        val total = textScore + suggestionBonus + proximityBonus
        if (total > bestScore) {
            bestScore = total
            bestIdx = idx
            bestTextScore = textScore
        }
    }

    // Require either convincing textual similarity OR explicit model agreement.
    if (bestIdx < 0) return null
    val confirmed = bestTextScore >= 0.24 || (validSuggestion != null && bestIdx == validSuggestion && bestScore >= 0.36)
    if (!confirmed) return null

    val confidence = (bestTextScore * 0.75 + if (bestIdx == validSuggestion) 0.25 else 0.0)
        .toFloat()
        .coerceIn(0.40f, 0.96f)
    return MatchedLyricResult(lineIndex = bestIdx, confidence = confidence)
}

/**
 * Resolves the active lyric line and next upcoming singable line for both
 * synced and unsynced lyrics (using audio [anchors] when available).
 *
 * Optional [syncedLeadMs] and [unsyncedLeadMs] allow animated display surfaces
 * (such as home-screen widgets) to anticipate line handovers so transitions
 * complete right on the vocal beat rather than lagging behind.
 */
fun currentAndNextLyricLines(
    lines: List<LyricLine>,
    positionMs: Long,
    durationMs: Long,
    anchors: List<UnsyncedLyricAnchor> = emptyList(),
    syncedLeadMs: Long = 0L,
    unsyncedLeadMs: Long = 0L,
): LiveLyricPreview? {
    if (lines.isEmpty()) return null

    if (isLyricsSynced(lines)) {
        val syncedPos = (positionMs + syncedLeadMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        val index = lines.indexOfLast { it.timeMs <= syncedPos }
        val active = lines.getOrNull(index)
        val upcoming = findNextSingableText(lines, index)
        if (active == null || !isSingableLyricLine(active)) {
            if (upcoming.isEmpty()) return null
            return LiveLyricPreview(
                current = "",
                next = upcoming,
                isSynced = true,
                isInstrumental = true,
            )
        }
        return LiveLyricPreview(
            current = active.text.trim(),
            next = upcoming,
            isSynced = true,
            isInstrumental = false,
        )
    }

    val estimated = estimateUnsyncedLineIndexWithAnchors(
        lines = lines,
        positionMs = positionMs,
        durationMs = durationMs,
        anchors = anchors,
        leadMs = unsyncedLeadMs,
    )
        .takeIf { it >= 0 }
        ?: lines.indexOfFirst(::isSingableLyricLine).takeIf { it >= 0 }
        ?: return null
    val currentText = lines[estimated].text.trim()
    val nextText = findNextSingableText(lines, estimated)
    return LiveLyricPreview(
        current = currentText,
        next = nextText,
        isSynced = false,
        isInstrumental = false,
    )
}

private fun vocalWindowMs(durationMs: Long): Pair<Long, Long> {
    val introMs = (durationMs * UNSYNCED_INTRO_FRACTION).toLong()
        .coerceIn(UNSYNCED_MIN_INTRO_MS, UNSYNCED_MAX_INTRO_MS)
        .coerceAtMost(durationMs / 4L)
    val outroMs = (durationMs * UNSYNCED_OUTRO_FRACTION).toLong()
        .coerceIn(UNSYNCED_MIN_OUTRO_MS, UNSYNCED_MAX_OUTRO_MS)
        .coerceAtMost(durationMs / 4L)
    val vocalStartMs = introMs
    val vocalEndMs = (durationMs - outroMs).coerceAtLeast(vocalStartMs + 1_000L)
    return vocalStartMs to vocalEndMs
}

private fun interpolateLineByWeight(
    lines: List<LyricLine>,
    fromIndex: Int,
    toIndex: Int,
    fraction: Double,
): Int {
    val start = fromIndex.coerceIn(0, lines.lastIndex)
    val end = toIndex.coerceIn(start, lines.lastIndex)
    if (start == end) return start

    val count = end - start + 1
    val weights = DoubleArray(count)
    var totalWeight = 0.0
    for (offset in 0 until count) {
        val text = lines[start + offset].text.trim()
        val weight = when {
            text.isEmpty() -> UNSYNCED_GAP_WEIGHT
            isGeniusSectionHeader(text) -> UNSYNCED_HEADER_WEIGHT
            else -> UNSYNCED_LINE_BASE_WEIGHT + text.length.coerceAtMost(UNSYNCED_MAX_LINE_CHARS)
        }
        weights[offset] = weight
        totalWeight += weight
    }
    if (totalWeight <= 0.0) return snapToSingable(lines, start, start, end)

    val targetWeight = fraction.coerceIn(0.0, 1.0) * totalWeight
    var accumulated = 0.0
    var landed = end
    for (offset in 0 until count) {
        accumulated += weights[offset]
        if (accumulated >= targetWeight) {
            landed = start + offset
            break
        }
    }
    return snapToSingable(lines, landed, start, end)
}

private fun snapToSingable(lines: List<LyricLine>, index: Int, minIdx: Int, maxIdx: Int): Int {
    val clamped = index.coerceIn(minIdx, maxIdx)
    if (isSingableLyricLine(lines[clamped])) return clamped
    for (i in (clamped + 1)..maxIdx) {
        if (isSingableLyricLine(lines[i])) return i
    }
    for (i in (clamped - 1) downTo minIdx) {
        if (isSingableLyricLine(lines[i])) return i
    }
    return clamped
}

private fun countSingableLines(lines: List<LyricLine>, fromIndex: Int, toIndex: Int): Int {
    var count = 0
    for (i in fromIndex.coerceAtLeast(0)..toIndex.coerceAtMost(lines.lastIndex)) {
        if (isSingableLyricLine(lines[i])) count++
    }
    return count
}

private fun charBigrams(s: String): Set<String> {
    if (s.length < 2) return emptySet()
    val set = HashSet<String>(s.length)
    for (i in 0 until s.length - 1) {
        set.add(s.substring(i, i + 2))
    }
    return set
}

private fun textRecallScore(
    heardNorm: String,
    heardBigrams: Set<String>,
    candidateNorm: String,
): Double {
    if (candidateNorm.isEmpty() || heardNorm.isEmpty()) return 0.0
    if (candidateNorm.contains(heardNorm) || heardNorm.contains(candidateNorm)) {
        val ratio = minOf(heardNorm.length, candidateNorm.length).toDouble() /
            maxOf(heardNorm.length, candidateNorm.length).toDouble()
        return (0.65 + 0.35 * ratio).coerceAtMost(1.0)
    }
    if (heardBigrams.isEmpty() || candidateNorm.length < 2) return 0.0
    val candBigrams = charBigrams(candidateNorm)
    if (candBigrams.isEmpty()) return 0.0
    var overlap = 0
    for (bg in heardBigrams) {
        if (bg in candBigrams) overlap++
    }
    if (overlap == 0) return 0.0
    val dice = (2.0 * overlap) / (heardBigrams.size + candBigrams.size)
    val maxRecall = overlap.toDouble() / minOf(heardBigrams.size, candBigrams.size).toDouble()
    return 0.55 * dice + 0.45 * maxRecall
}

private fun findNextSingableText(lines: List<LyricLine>, afterIndex: Int): String {
    val start = (afterIndex + 1).coerceAtLeast(0)
    for (i in start until lines.size) {
        if (isSingableLyricLine(lines[i])) return lines[i].text.trim()
    }
    return ""
}

private const val UNSYNCED_INTRO_FRACTION = 0.08
private const val UNSYNCED_OUTRO_FRACTION = 0.07
private const val UNSYNCED_MIN_INTRO_MS = 3_000L
private const val UNSYNCED_MAX_INTRO_MS = 16_000L
private const val UNSYNCED_MIN_OUTRO_MS = 2_500L
private const val UNSYNCED_MAX_OUTRO_MS = 14_000L
private const val UNSYNCED_LINE_BASE_WEIGHT = 8.0
private const val UNSYNCED_GAP_WEIGHT = 4.0
private const val UNSYNCED_HEADER_WEIGHT = 1.5
private const val UNSYNCED_MAX_LINE_CHARS = 64
