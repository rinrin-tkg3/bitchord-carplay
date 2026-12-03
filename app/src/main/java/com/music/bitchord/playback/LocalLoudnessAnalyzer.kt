package com.music.bitchord.playback

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.playback.audio.LoudnessMeter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext

/**
 * Fast background ITU-R BS.1770-4 loudness scanner for local and downloaded files.
 *
 * Downloaded songs and local audio files never go through [com.music.bitchord.data.innertube.StreamResolver],
 * so without measuring them they have no loudness figure on first play. Decoding two
 * short representative windows (around 25% and 55% into the track, avoiding quiet
 * intros/outros) takes ~150-350 ms on hardware codecs and yields an integrated LUFS
 * close to the full-track measurement.
 */
object LocalLoudnessAnalyzer {

    private const val TAG = "BitChordLoudness"
    private const val DECODE_TIMEOUT_US = 10_000L
    private const val WINDOW_SECONDS = 12.0
    private const val MAX_TOTAL_SECONDS = 24.0
    private const val MAX_DECODE_ITERATIONS = 4_000

    /**
     * Measures [uriString] (`file://` or `content://`) and returns its `loudnessDb`
     * relative to [LoudnessStore.TARGET_LUFS] (-14 LUFS), or null if unreadable/unsupported.
     */
    suspend fun measureLoudnessDb(context: Context, uriString: String): Double? = withContext(Dispatchers.IO) {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return@withContext null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "file" && scheme != "content") return@withContext null
        if (uriString.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) return@withContext null

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            if (scheme == "file") {
                val path = uri.path ?: return@withContext null
                val file = File(path)
                if (!file.isFile || file.length() <= 0L) return@withContext null
                extractor.setDataSource(path)
            } else {
                extractor.setDataSource(context, uri, null)
            }

            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) return@withContext null

            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            extractor.selectTrack(audioTrackIndex)

            val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
            } else {
                0L
            }

            val windowsUs = if (durationUs >= 45_000_000L) {
                // Sample verse + chorus regions to avoid quiet intros/outros.
                listOf((durationUs * 0.22).toLong(), (durationUs * 0.55).toLong())
            } else if (durationUs >= 18_000_000L) {
                listOf((durationUs * 0.15).toLong())
            } else {
                listOf(0L)
            }

            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            val meter = LoudnessMeter()
            var sampleRate = inputFormat.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, 48_000)
            var channels = inputFormat.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 2)
            var pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT
            var meterConfigured = false
            var pcm16Scratch = ShortArray(0)
            var floatScratch = FloatArray(0)

            val bufferInfo = MediaCodec.BufferInfo()
            var totalDecodedFrames = 0L

            for (windowStartUs in windowsUs) {
                coroutineContext.ensureActive()
                if (windowStartUs > 0L) {
                    extractor.seekTo(windowStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    decoder.flush()
                    if (meterConfigured) meter.flushTransient()
                }
                val windowFrameBudget = if (windowsUs.size > 1) {
                    (WINDOW_SECONDS * sampleRate).toLong()
                } else {
                    (MAX_TOTAL_SECONDS * sampleRate).toLong()
                }
                var windowFrames = 0L
                var inputDone = false
                var outputDone = false
                var iterations = 0

                while (!outputDone && iterations++ < MAX_DECODE_ITERATIONS) {
                    coroutineContext.ensureActive()
                    if (!inputDone) {
                        val inputIndex = decoder.dequeueInputBuffer(DECODE_TIMEOUT_US)
                        if (inputIndex >= 0) {
                            val inputBuffer = decoder.getInputBuffer(inputIndex)
                            if (inputBuffer != null) {
                                val readSize = extractor.readSampleData(inputBuffer, 0)
                                if (readSize < 0) {
                                    decoder.queueInputBuffer(
                                        inputIndex,
                                        0,
                                        0,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                    )
                                    inputDone = true
                                } else {
                                    val pts = extractor.sampleTime.coerceAtLeast(0L)
                                    decoder.queueInputBuffer(inputIndex, 0, readSize, pts, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, DECODE_TIMEOUT_US)
                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = decoder.outputFormat
                            sampleRate = outFmt.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                            channels = outFmt.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, channels)
                            pcmEncoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                                outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ) {
                                outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            } else {
                                android.media.AudioFormat.ENCODING_PCM_16BIT
                            }
                            if (sampleRate > 0 && channels in 1..8) {
                                meter.configure(sampleRate, channels)
                                meterConfigured = true
                            }
                        }
                        outputIndex >= 0 -> {
                            if (bufferInfo.size > 0) {
                                if (!meterConfigured && sampleRate > 0 && channels in 1..8) {
                                    meter.configure(sampleRate, channels)
                                    meterConfigured = true
                                }
                                val outBuf = decoder.getOutputBuffer(outputIndex)
                                if (outBuf != null && meterConfigured) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    outBuf.order(ByteOrder.LITTLE_ENDIAN)
                                    val frames = when (pcmEncoding) {
                                        android.media.AudioFormat.ENCODING_PCM_FLOAT -> {
                                            val sampleCount = bufferInfo.size / 4
                                            val frameCount = sampleCount / channels
                                            if (frameCount > 0) {
                                                val needed = frameCount * channels
                                                if (floatScratch.size < needed) floatScratch = FloatArray(needed)
                                                outBuf.asFloatBuffer().get(floatScratch, 0, needed)
                                                meter.process(floatScratch, frameCount)
                                            }
                                            frameCount
                                        }
                                        else -> {
                                            val sampleCount = bufferInfo.size / 2
                                            val frameCount = sampleCount / channels
                                            if (frameCount > 0) {
                                                val needed = frameCount * channels
                                                if (pcm16Scratch.size < needed) pcm16Scratch = ShortArray(needed)
                                                outBuf.asShortBuffer().get(pcm16Scratch, 0, needed)
                                                meter.processPcm16(pcm16Scratch, frameCount)
                                            }
                                            frameCount
                                        }
                                    }
                                    windowFrames += frames
                                    totalDecodedFrames += frames
                                }
                            }
                            decoder.releaseOutputBuffer(outputIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ||
                                windowFrames >= windowFrameBudget
                            ) {
                                outputDone = true
                            }
                        }
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (inputDone && iterations > 64) outputDone = true
                        }
                    }
                }
            }

            if (totalDecodedFrames <= 0L) return@withContext null
            val integratedLufs = meter.finish() ?: return@withContext null
            val loudnessDb = LoudnessStore.lufsToLoudnessDb(integratedLufs)
            Log.d(
                TAG,
                "Measured local loudness for ${uri.lastPathSegment}: " +
                    "${"%.1f".format(integratedLufs)} LUFS (loudnessDb=${"%+.1f".format(loudnessDb)})",
            )
            loudnessDb
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.d(TAG, "Local loudness scan skipped for $uriString: ${e.message}")
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, defaultValue: Int): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(defaultValue) else defaultValue
}
