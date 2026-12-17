package com.music.bitchord.playback

/**
 * Pure right-to-left scrolling marquee windowing for car head units and
 * Bluetooth AVRCP displays that truncate long Title / Artist / Album fields
 * with `"..."` past a fixed display width.
 *
 * Counts width in Japanese head-unit full-width character units (`maxChars` =
 * `maxChars * 2` half-width cells):
 * - Half-width ASCII (English letters, digits, spaces, punctuation) and
 *   half-width Katakana take **1 half-width unit** (2 chars = 1 hiragana slot).
 * - Full-width characters (Hiragana, Katakana, Kanji, full-width symbols,
 *   emoji, etc.) take **2 half-width units** (1 char = 1 hiragana slot).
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

    /**
     * Width of a single Unicode codepoint in half-width cells:
     * `1` for ASCII printable (`0x20..0x7E`) and half-width Katakana (`0xFF61..0xFF9F`),
     * `2` for full-width Japanese / CJK / emoji / wide symbols.
     */
    fun halfWidthUnits(codePoint: Int): Int =
        if (codePoint in 0x0020..0x007E || codePoint in 0xFF61..0xFF9F) 1 else 2

    /** Total display width of [text] in half-width cells (`2` per full-width character). */
    fun displayWidthUnits(text: String): Int {
        var total = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val cp = if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                val high = c.code - 0xD800
                val low = text[i + 1].code - 0xDC00
                i += 2
                0x10000 + (high shl 10) + low
            } else {
                i += 1
                c.code
            }
            total += halfWidthUnits(cp)
        }
        return total
    }

    /** Returns true when [text] exceeds [maxChars] full-width units (`maxChars * 2` half-width cells). */
    fun needsScroll(text: String?, maxChars: Int): Boolean {
        if (text.isNullOrBlank()) return false
        val maxUnits = maxChars.coerceIn(MIN_MAX_CHARS, MAX_MAX_CHARS) * 2
        return displayWidthUnits(text) > maxUnits
    }

    /**
     * Returns the visible substring fitting within `maxChars` full-width units
     * (`maxChars * 2` half-width cells) at animation [tick].
     *
     * - Text fitting inside the width budget is returned unchanged.
     * - Longer text holds at the beginning for [START_HOLD_STEPS] ticks so the
     *   listener can read the start cleanly, then scrolls 1 character right-to-left
     *   per tick with a `"　　"` gap before looping back to the start.
     */
    fun windowAt(text: String, maxChars: Int, tick: Int): String {
        val maxUnits = maxChars.coerceIn(MIN_MAX_CHARS, MAX_MAX_CHARS) * 2
        val cps = toCodePoints(text)
        var totalUnits = 0
        for (cp in cps) totalUnits += halfWidthUnits(cp)
        if (totalUnits <= maxUnits) return text

        val sep = toCodePoints(LOOP_SEPARATOR)
        val tapeSize = cps.size + sep.size
        val cycleLen = START_HOLD_STEPS + tapeSize
        val safeTick = if (tick >= 0) tick % cycleLen else ((tick % cycleLen) + cycleLen) % cycleLen
        val offset = if (safeTick < START_HOLD_STEPS) 0 else safeTick - START_HOLD_STEPS

        val sb = StringBuilder(maxUnits)
        var usedUnits = 0
        for (i in 0 until tapeSize) {
            val pos = (offset + i) % tapeSize
            val cp = if (pos < cps.size) cps[pos] else sep[pos - cps.size]
            val w = halfWidthUnits(cp)
            if (usedUnits + w > maxUnits) break
            appendCodePoint(sb, cp)
            usedUnits += w
            if (usedUnits == maxUnits) break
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
