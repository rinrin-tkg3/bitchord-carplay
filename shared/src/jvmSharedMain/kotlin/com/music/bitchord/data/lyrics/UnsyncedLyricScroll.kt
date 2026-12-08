package com.music.bitchord.data.lyrics

/**
 * Current and upcoming lyric lines for compact live surfaces (home screen widgets,
 * lock screen / AOD metadata, and unsynced lyrics estimation).
 */
data class LiveLyricPreview(
    val current: String,
    val next: String = "",
    val isSynced: Boolean = true,
    val isInstrumental: Boolean = false,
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
 * [positionMs] within a track of length [durationMs].
 *
 * Uses proportional character-weighted line durations with intro/outro margins
 * and stanza-break breathing room, skipping blank lines and `[Verse]` headers
 * so the returned index always points to a singable line (or `-1` if none exist).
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

    val introMs = (durationMs * UNSYNCED_INTRO_FRACTION).toLong()
        .coerceIn(UNSYNCED_MIN_INTRO_MS, UNSYNCED_MAX_INTRO_MS)
        .coerceAtMost(durationMs / 4L)
    val outroMs = (durationMs * UNSYNCED_OUTRO_FRACTION).toLong()
        .coerceIn(UNSYNCED_MIN_OUTRO_MS, UNSYNCED_MAX_OUTRO_MS)
        .coerceAtMost(durationMs / 4L)
    val vocalStartMs = introMs
    val vocalEndMs = (durationMs - outroMs).coerceAtLeast(vocalStartMs + 1_000L)

    if (positionMs <= vocalStartMs) return firstSingable
    if (positionMs >= vocalEndMs) return lastSingable

    val weights = DoubleArray(lines.size)
    var totalWeight = 0.0
    for (i in lines.indices) {
        val text = lines[i].text.trim()
        val weight = when {
            text.isEmpty() -> UNSYNCED_GAP_WEIGHT
            isGeniusSectionHeader(text) -> UNSYNCED_HEADER_WEIGHT
            else -> UNSYNCED_LINE_BASE_WEIGHT + text.length.coerceAtMost(UNSYNCED_MAX_LINE_CHARS)
        }
        weights[i] = weight
        totalWeight += weight
    }
    if (totalWeight <= 0.0) return firstSingable

    val progress = ((positionMs - vocalStartMs).toDouble() / (vocalEndMs - vocalStartMs).toDouble())
        .coerceIn(0.0, 1.0)
    val targetWeight = progress * totalWeight

    var accumulated = 0.0
    var landed = lastSingable
    for (i in lines.indices) {
        accumulated += weights[i]
        if (accumulated >= targetWeight) {
            landed = i
            break
        }
    }

    if (isSingableLyricLine(lines[landed])) return landed
    for (i in (landed + 1)..lastSingable) {
        if (isSingableLyricLine(lines[i])) return i
    }
    for (i in (landed - 1) downTo firstSingable) {
        if (isSingableLyricLine(lines[i])) return i
    }
    return firstSingable
}

/**
 * Resolves the active lyric line and next upcoming singable line for both
 * synced and unsynced lyrics.
 */
fun currentAndNextLyricLines(
    lines: List<LyricLine>,
    positionMs: Long,
    durationMs: Long,
): LiveLyricPreview? {
    if (lines.isEmpty()) return null

    if (isLyricsSynced(lines)) {
        val index = lines.indexOfLast { it.timeMs <= positionMs }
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

    val estimated = estimateUnsyncedLineIndex(lines, positionMs, durationMs)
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
