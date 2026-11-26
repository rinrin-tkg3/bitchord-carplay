package com.music.bitchord.data.lyrics

/**
 * Global safety validation for decoded lyrics across all providers.
 *
 * Catches:
 * 1. Binary / encrypted payloads masquerading as plain text — specifically
 *    PetitLyrics SyncPower LSD binary (`lyricsType = 2`, magic `MHDROBJT` / `MLRCOBJT`)
 *    which previously leaked raw binary gibberish onto the lyrics screen.
 * 2. Mojibake / replacement-character floods (`\uFFFD`) or raw control characters.
 * 3. Severe version-length mismatches where synced timestamps clearly belong to a
 *    different cut (e.g. 4-minute full-version lyrics on a 1:30 TV-size track, or
 *    1:20 TV-size lyrics on a 4:00 full track).
 */
object LyricsSanity {

    private val LSD_MAGIC = listOf("MHDROBJT", "MLRCOBJT", "MENDROBJ")

    fun isGarbledOrBinary(raw: String): Boolean {
        if (raw.isBlank()) return true
        val head = raw.take(256)
        if (LSD_MAGIC.any { head.contains(it, ignoreCase = false) }) return true

        var replacementCount = 0
        var controlCount = 0
        var nonWhitespace = 0
        for (ch in raw) {
            if (ch.isWhitespace()) continue
            nonWhitespace++
            when {
                ch == '\uFFFD' -> replacementCount++
                ch.code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t' -> controlCount++
                ch.code in 0x7F..0x9F -> controlCount++
            }
        }
        if (nonWhitespace == 0) return true
        if (controlCount >= 3 || (controlCount.toDouble() / nonWhitespace) > 0.02) return true
        if (replacementCount >= 3 && (replacementCount.toDouble() / nonWhitespace) > 0.03) return true
        return false
    }

    /**
     * Validates parsed [lines] against basic text sanity and [durationMs] timing bounds.
     */
    fun isValidLines(lines: List<LyricLine>, durationMs: Long): Boolean {
        val sung = lines.filterNot { it.isGap }
        if (sung.isEmpty()) return false
        val joined = sung.joinToString("\n") { it.text }
        if (isGarbledOrBinary(joined)) return false

        val timed = sung.filter { it.timeMs > 0L }
        if (timed.isNotEmpty() && durationMs > 45_000L) {
            val lastMs = timed.maxOf { maxOf(it.timeMs, it.sungUntilMs ?: it.timeMs) }
            // Lyrics running far past the end of the track -> clearly a longer cut (e.g. full lyrics on TV size)
            if (lastMs > durationMs + 22_000L) return false
            // For normal full-length songs (>= 2m30s), synced lyrics ending in the first 40%
            // with very few lines -> clearly a short / TV-size / preview cut
            if (durationMs >= 150_000L && lastMs < (durationMs * 0.40).toLong() && timed.size < 16) {
                return false
            }
        }
        return true
    }
}
