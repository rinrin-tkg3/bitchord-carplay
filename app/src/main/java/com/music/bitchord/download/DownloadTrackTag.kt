package com.music.bitchord.download

import android.content.Context
import android.net.Uri
import com.music.bitchord.data.model.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * Custom metadata field embedded alongside `BITCHORD_LYRICS` inside downloaded
 * `.m4a`, `.flac`, and `.webm` files so BitChord can reliably recover track
 * identity (`videoId`), `Auto`/`DL` badges, audio format badge, and lyrics
 * source across uninstalls or MediaStore re-indexing.
 */
internal const val BITCHORD_TRACK_META_FIELD = "BITCHORD_TRACK_META"

@Serializable
internal data class BitChordTrackMeta(
    val v: Int = 1,
    val videoId: String,
    val auto: Boolean = false,
    val format: String? = null,
    val lyricsSource: String? = null,
    val album: String? = null,
    val durationText: String? = null,
    val thumbnailUrl: String? = null,
)

internal object DownloadTrackTag {

    private const val MAX_HEADER_BYTES = 16 * 1024 * 1024
    private const val WEBM_TAIL_READ_BYTES = 2 * 1024 * 1024

    private val FLAC_MAGIC = "fLaC".toByteArray(Charsets.US_ASCII)
    private val MATROSKA_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
    private val FTYP = "ftyp".toByteArray(Charsets.US_ASCII)
    private val DATA_ATOM = "data".toByteArray(Charsets.US_ASCII)
    private val NAME_ATOM = "name".toByteArray(Charsets.US_ASCII)
    private val ID_TAGNAME = byteArrayOf(0x45, 0xA3.toByte())
    private val ID_TAGSTRING = byteArrayOf(0x44, 0x87.toByte())

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encode(meta: BitChordTrackMeta): String =
        json.encodeToString(BitChordTrackMeta.serializer(), meta)

    fun decode(raw: String): BitChordTrackMeta? = runCatching {
        json.decodeFromString(BitChordTrackMeta.serializer(), raw.trim())
            .takeIf { it.videoId.isNotBlank() }
    }.getOrNull()

    fun buildForTrack(
        asked: Song,
        fetched: Song,
        isAutoDownloaded: Boolean,
        downloadFormat: String?,
        lyricsSource: String?,
    ): String {
        val album = fetched.albumName?.takeIf { it.isNotBlank() }
            ?: asked.albumName?.takeIf { it.isNotBlank() }
        val duration = asked.durationText?.takeIf { it.isNotBlank() }
            ?: fetched.durationText?.takeIf { it.isNotBlank() }
        val thumb = asked.thumbnailUrl?.takeIf { it.startsWith("http") }
            ?: fetched.thumbnailUrl?.takeIf { it.startsWith("http") }
        return encode(
            BitChordTrackMeta(
                v = 1,
                videoId = asked.videoId,
                auto = isAutoDownloaded,
                format = downloadFormat?.takeIf { it.isNotBlank() },
                lyricsSource = lyricsSource?.trim()?.takeIf { it.isNotBlank() },
                album = album,
                durationText = duration,
                thumbnailUrl = thumb,
            ),
        )
    }

    /**
     * Reads [BitChordTrackMeta] from container bytes produced by [Mp4Tagger],
     * [FlacTagger], or [WebmTagger]. Returns null for untagged or unrecognized files.
     */
    fun readFromBytes(bytes: ByteArray): BitChordTrackMeta? {
        val raw = when {
            bytes.startsWith(FLAC_MAGIC) -> flac(bytes)
            bytes.startsWith(MATROSKA_MAGIC) -> matroska(bytes)
            bytes.isMp4() -> mp4(bytes)
            else -> null
        } ?: return null
        return decode(raw)
    }

    fun readFromUri(context: Context, uri: Uri): BitChordTrackMeta? {
        return runCatching {
            if (uri.scheme == "file") {
                val file = uri.path?.let(::File)?.takeIf(File::isFile) ?: return null
                readFromFile(file)
            } else {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    readFromBytes(stream.readAtMost(MAX_HEADER_BYTES))
                }
            }
        }.getOrNull()
    }

    private fun readFromFile(file: File): BitChordTrackMeta? {
        if (file.length() <= MAX_HEADER_BYTES) {
            return readFromBytes(file.readBytes())
        }
        // Check prefix first (handles FLAC cleanly and faststart MP4s).
        val head = file.inputStream().use { it.readAtMost(MAX_HEADER_BYTES) }
        readFromBytes(head)?.let { return it }
        // WebM appends Tags at the end of Segment.
        if (head.startsWith(MATROSKA_MAGIC)) {
            val tailBytes = minOf(file.length(), WEBM_TAIL_READ_BYTES.toLong()).toInt()
            val tail = ByteArray(tailBytes)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(file.length() - tailBytes)
                raf.readFully(tail)
            }
            matroska(tail)?.let(::decode)?.let { return it }
        }
        return null
    }

    // ---- MP4 ----

    private fun mp4(bytes: ByteArray): String? {
        val moov = topLevelBox(bytes, "moov") ?: return null
        val end = moov.last + 1
        val needle = BITCHORD_TRACK_META_FIELD.toByteArray(Charsets.UTF_8)
        var at = moov.first
        while (true) {
            val found = bytes.indexOf(needle, at, end) ?: return null
            // Confirm `BITCHORD_TRACK_META` sits inside an iTunes `name` FullBox payload:
            // [size(4)]["name"(4)][version/flags(4)][name bytes...]
            val isNameBox = found >= 12 &&
                bytes.matchesAt(found - 8, NAME_ATOM)
            if (isNameBox) {
                val data = bytes.indexOf(DATA_ATOM, found + needle.size, end) ?: return null
                dataText(bytes, data, end)?.let { return it }
            }
            at = found + needle.size
        }
    }

    private fun topLevelBox(bytes: ByteArray, type: String): IntRange? {
        var pos = 0
        while (pos + 8 <= bytes.size) {
            val declared = readU32(bytes, pos)
            var headerLen = 8
            var size = declared
            if (declared == 1L) {
                if (pos + 16 > bytes.size) return null
                size = readU64(bytes, pos + 8)
                headerLen = 16
            } else if (declared == 0L) {
                size = (bytes.size - pos).toLong()
            }
            if (size < headerLen || size > Int.MAX_VALUE) return null
            val end = (pos + size).toInt().coerceAtMost(bytes.size)
            if (String(bytes, pos + 4, 4, Charsets.ISO_8859_1) == type) return pos until end
            pos += size.toInt()
        }
        return null
    }

    private fun dataText(bytes: ByteArray, dataAt: Int, endExclusive: Int): String? {
        val start = dataAt - 4
        if (start < 0 || dataAt + 12 > endExclusive) return null
        val size = readU32(bytes, start).toInt()
        if (size <= 16 || start + size > endExclusive) return null
        if (readU32(bytes, dataAt + 4).toInt() != 1) return null
        return String(bytes, dataAt + 12, start + size - (dataAt + 12), Charsets.UTF_8)
    }

    // ---- FLAC ----

    private fun flac(bytes: ByteArray): String? {
        var pos = FLAC_MAGIC.size
        while (pos + 4 <= bytes.size) {
            val flags = bytes[pos].toInt() and 0xFF
            val length = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            val start = pos + 4
            if (start + length > bytes.size) return null
            if (flags and 0x7F == 4) {
                return vorbisComment(bytes, start, start + length)
            }
            if (flags and 0x80 != 0) return null
            pos = start + length
        }
        return null
    }

    private fun vorbisComment(bytes: ByteArray, start: Int, end: Int): String? {
        var pos = start
        fun u32(): Int? {
            if (pos + 4 > end) return null
            val v = (bytes[pos].toInt() and 0xFF) or
                ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }
        val vendor = u32() ?: return null
        pos += vendor
        val count = u32() ?: return null
        repeat(count.coerceAtMost(4_096)) {
            val length = u32() ?: return null
            if (length < 0 || pos + length > end) return null
            val entry = String(bytes, pos, length, Charsets.UTF_8)
            pos += length
            val name = entry.substringBefore('=').uppercase()
            if (name == BITCHORD_TRACK_META_FIELD) {
                val value = entry.substringAfter('=', "")
                if (value.isNotBlank()) return value
            }
        }
        return null
    }

    // ---- WebM / Matroska ----

    private fun matroska(bytes: ByteArray): String? {
        val needle = BITCHORD_TRACK_META_FIELD.toByteArray(Charsets.US_ASCII)
        var from = 0
        while (true) {
            val at = bytes.indexOf(needle, from, bytes.size) ?: return null
            from = at + needle.size
            if (at < 3 || bytes[at - 3] != ID_TAGNAME[0] || bytes[at - 2] != ID_TAGNAME[1]) continue
            if ((bytes[at - 1].toInt() and 0x7F) != needle.size) continue
            val string = bytes.indexOf(ID_TAGSTRING, from, bytes.size) ?: continue
            val size = readVint(bytes, string + 2) ?: continue
            val valueAt = string + 2 + size.width
            if (size.value <= 0 || valueAt + size.value > bytes.size) continue
            val value = String(bytes, valueAt, size.value.toInt(), Charsets.UTF_8)
            if (value.isNotBlank()) return value
        }
    }

    private class Vint(val value: Long, val width: Int)

    private fun readVint(bytes: ByteArray, offset: Int): Vint? {
        if (offset >= bytes.size) return null
        val first = bytes[offset].toInt() and 0xFF
        if (first == 0) return null
        var width = 1
        var mask = 0x80
        while (first and mask == 0) {
            mask = mask shr 1
            width++
        }
        if (offset + width > bytes.size) return null
        var value = (first and mask.inv() and 0xFF).toLong()
        for (i in 1 until width) value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        return Vint(value, width)
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun ByteArray.matchesAt(offset: Int, pattern: ByteArray): Boolean {
        if (offset < 0 || offset + pattern.size > size) return false
        return pattern.indices.all { this[offset + it] == pattern[it] }
    }

    private fun ByteArray.isMp4(): Boolean =
        size >= 8 && matchesAt(4, FTYP)

    private fun ByteArray.indexOf(needle: ByteArray, from: Int, toExclusive: Int): Int? {
        val last = toExclusive.coerceAtMost(size) - needle.size
        if (last < from) return null
        for (i in from..last) {
            if (matchesAt(i, needle)) return i
        }
        return null
    }

    private fun readU32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    private fun readU64(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        return value
    }

    private fun InputStream.readAtMost(max: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(max, 1 shl 16))
        val buffer = ByteArray(1 shl 16)
        var total = 0
        while (total < max) {
            val read = read(buffer, 0, minOf(buffer.size, max - total))
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        return out.toByteArray()
    }
}
