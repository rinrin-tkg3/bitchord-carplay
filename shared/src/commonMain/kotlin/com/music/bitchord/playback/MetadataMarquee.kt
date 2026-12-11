package com.music.bitchord.playback

/**
 * Pure right-to-left scrolling marquee windowing for car head units and
 * Bluetooth AVRCP displays that truncate long Title / Artist / Album fields
 * with `"..."` past a fixed character count.
 *
 * Operates on Unicode codepoints so multi-byte Japanese characters and emoji
 * surrogate pairs are never split.
 */
object MetadataMarquee {

    const val MIN_MAX_CHARS = 8
    const val MAX_MAX_CHARS = 32
    const val DEFAULT_MAX_CHARS = 16
    const val DEFAULT_STEP_MS = 500L
    const val START_HOLD_STEPS = 3

    private const val LOOP_SEPARATOR = "　　"

    /** Returns true when [text] exceeds [maxChars] codepoints and needs scrolling. */
    fun needsScroll(text: String?, maxChars: Int): Boolean {
        if (text.isNullOrBlank()) return false
        val limit = maxChars.coerceIn(MIN_MAX_CHARS, MAX_MAX_CHARS)
        return codePointCount(text) > limit
    }

    /**
     * Returns the visible substring of length `<= maxChars` at animation [tick].
     *
     * - Text fitting inside [maxChars] is returned unchanged.
     * - Longer text holds at the beginning for [START_HOLD_STEPS] ticks so the
     *   listener can read the start cleanly, then scrolls 1 character right-to-left
     *   per tick with a `"　　"` gap before looping back to the start.
     */
    fun windowAt(text: String, maxChars: Int, tick: Int): String {
        val limit = maxChars.coerceIn(MIN_MAX_CHARS, MAX_MAX_CHARS)
        val cps = toCodePoints(text)
        if (cps.size <= limit) return text

        val sep = toCodePoints(LOOP_SEPARATOR)
        val tapeSize = cps.size + sep.size
        val cycleLen = START_HOLD_STEPS + tapeSize
        val safeTick = if (tick >= 0) tick % cycleLen else ((tick % cycleLen) + cycleLen) % cycleLen
        val offset = if (safeTick < START_HOLD_STEPS) 0 else safeTick - START_HOLD_STEPS

        val sb = StringBuilder(limit * 2)
        for (i in 0 until limit) {
            val pos = (offset + i) % tapeSize
            val cp = if (pos < cps.size) cps[pos] else sep[pos - cps.size]
            appendCodePoint(sb, cp)
        }
        return sb.toString()
    }

    private fun codePointCount(s: String): Int {
        var count = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            i += if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) 2 else 1
            count++
        }
        return count
    }

    private fun toCodePoints(s: String): IntArray {
        val out = IntArray(codePointCount(s))
        var idx = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                val high = c.code - 0xD800
                val low = s[i + 1].code - 0xDC00
                out[idx++] = 0x10000 + (high shl 10) + low
                i += 2
            } else {
                out[idx++] = c.code
                i += 1
            }
        }
        return out
    }

    private fun appendCodePoint(sb: StringBuilder, cp: Int) {
        if (cp <= 0xFFFF) {
            sb.append(cp.toChar())
        } else {
            val v = cp - 0x10000
            sb.append(((v ushr 10) + 0xD800).toChar())
            sb.append(((v and 0x3FF) + 0xDC00).toChar())
        }
    }
}
