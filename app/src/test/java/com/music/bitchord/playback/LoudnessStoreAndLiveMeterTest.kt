package com.music.bitchord.playback

import com.music.bitchord.playback.audio.AudioBlock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

class LoudnessStoreAndLiveMeterTest {

    private val sampleRate = 48_000

    @Test
    fun `store persists loudnessDb across instances`() {
        val dir = createTempDirectory("loudness-store").toFile().also(File::deleteOnExit)
        val file = File(dir, "loudness_lufs.json")

        val writer = LoudnessStore { file }
        writer.preload()
        writer.record("loud_track", 5.5)
        writer.record("quiet_track", -6.2)
        writer.flush()

        val reader = LoudnessStore { file }
        reader.preload()
        assertEquals(5.5, reader.loudnessDbFor("loud_track")!!, 0.01)
        assertEquals(-6.2, reader.loudnessDbFor("quiet_track")!!, 0.01)
    }

    @Test
    fun `lufs and loudnessDb conversions are inverses around -14 LUFS`() {
        val loudDb = LoudnessStore.lufsToLoudnessDb(-8.5)
        assertEquals(5.5, loudDb, 1e-6)
        assertEquals(-8.5, LoudnessStore.loudnessDbToLufs(loudDb), 1e-6)

        val quietDb = LoudnessStore.lufsToLoudnessDb(-20.0)
        assertEquals(-6.0, quietDb, 1e-6)
        assertEquals(-20.0, LoudnessStore.loudnessDbToLufs(quietDb), 1e-6)
    }

    @Test
    fun `live meter attenuates unknown loud track toward -14 LUFS`() {
        val observed = mutableListOf<Pair<Double, Boolean>>()
        val proc = LoudnessProcessor().apply {
            knownGainFor = { null }
            liveMeasureEnabled = true
            onLiveLoudnessUpdated = { _, db, trusted -> observed += db to trusted }
            configure(sampleRate, 2)
            track("downloaded-loud", null)
        }

        // -8 dBFS stereo 1 kHz sine is ~-8 LUFS (+6 dB louder than -14 LUFS)
        val amp = 10.0.pow(-8.0 / 20.0).toFloat()
        val lastBlock = feedSine(proc, amp, seconds = 3.5)

        // Should have attenuated by ~6 dB (amplitude ~0.5x of original)
        val outPeak = peak(lastBlock)
        assertTrue("Expected attenuation below original amp $amp, got $outPeak", outPeak < amp * 0.65f)
        assertNotNull(proc.liveLoudnessDbFor("downloaded-loud"))
        assertEquals(6.0, proc.liveLoudnessDbFor("downloaded-loud")!!, 0.5)
        assertTrue("Expected trusted live callback", observed.any { it.second })
    }

    @Test
    fun `live meter boosts unknown quiet track toward -14 LUFS`() {
        val proc = LoudnessProcessor().apply {
            knownGainFor = { null }
            liveMeasureEnabled = true
            configure(sampleRate, 2)
            track("downloaded-quiet", null)
        }

        // -22 dBFS stereo 1 kHz sine is ~-22 LUFS (-8 dB quieter than -14 LUFS)
        val amp = 10.0.pow(-22.0 / 20.0).toFloat()
        val lastBlock = feedSine(proc, amp, seconds = 4.0)

        val outPeak = peak(lastBlock)
        assertTrue("Expected boost above original amp $amp, got $outPeak", outPeak > amp * 1.45f)
        assertTrue("Expected limiter ceiling respected", outPeak <= 1.0f)
    }

    @Test
    fun `disabled normalization stays bit-exact even with knownGainFor wired`() {
        val proc = LoudnessProcessor().apply {
            knownGainFor = { 1f }
            liveMeasureEnabled = false
            configure(sampleRate, 2)
            track("track", null)
        }
        val block = sineBlock(0.75f)
        val before = block.samples.copyOf()
        proc.process(block)
        assertArrayEquals(before, block.samples, 0f)
    }

    @Test
    fun `switching from live meter to newly scanned store gain converges smoothly`() {
        val store = mutableMapOf<String, Float>()
        val proc = LoudnessProcessor().apply {
            knownGainFor = { store[it] }
            liveMeasureEnabled = true
            configure(sampleRate, 2)
            track("scanned-track", null)
        }

        // Initial playback before background scan completes
        val amp = 10.0.pow(-8.0 / 20.0).toFloat()
        feedSine(proc, amp, seconds = 0.5)

        // Background LocalLoudnessAnalyzer finishes and writes -6 dB gain (0.5 linear)
        store["scanned-track"] = 0.5f
        val settled = feedSine(proc, amp, seconds = 0.3)
        assertEquals(amp * 0.5f, peak(settled), 0.02f)
    }

    @Test
    fun `unknown loud track is attenuated from sample 0 with no loud burst`() {
        val proc = LoudnessProcessor().apply {
            knownGainFor = { null }
            liveMeasureEnabled = true
            configure(sampleRate, 2)
            track("brand-new-loud", null)
        }

        // -7 dBFS stereo sine (~-7 LUFS, +7 dB hotter than -14 LUFS)
        val amp = 10.0.pow(-7.0 / 20.0).toFloat()
        val firstBlock = sineBlock(amp, frames = 2048)
        proc.process(firstBlock)

        // Must already be attenuated on block #0 (no brief unattenuated loud burst!).
        val firstPeak = peak(firstBlock)
        assertTrue(
            "Expected immediate attenuation on block #0 (orig amp=$amp, got peak=$firstPeak)",
            firstPeak < amp * 0.65f,
        )
    }

    @Test
    fun `switching to a new known track snaps immediately on sample 0`() {
        val gains = mapOf("quiet" to 1.6f, "loud" to 0.45f)
        val proc = LoudnessProcessor().apply {
            knownGainFor = { gains[it] }
            liveMeasureEnabled = true
            configure(sampleRate, 2)
            track("quiet", "loud")
        }

        // Play quiet track so currentGain is elevated (+4 dB)
        feedSine(proc, 0.2f, seconds = 0.2)

        // Switch track without an intermediate flush: must snap immediately to track "loud"'s gain.
        proc.track("loud", null)
        val firstBlock = sineBlock(0.8f, frames = 2048)
        proc.process(firstBlock)
        assertEquals(0.8f * 0.45f, peak(firstBlock), 0.02f)
    }

    private fun sineBlock(amplitude: Float, frames: Int = 4096): AudioBlock {
        val block = AudioBlock(channelCount = 2, capacityFrames = frames)
        for (f in 0 until frames) {
            val v = amplitude * sin(2.0 * PI * 1000.0 * f / sampleRate).toFloat()
            block.samples[f * 2] = v
            block.samples[f * 2 + 1] = v
        }
        block.setFrameCount(frames)
        return block
    }

    private fun feedSine(proc: LoudnessProcessor, amplitude: Float, seconds: Double): AudioBlock {
        val chunkFrames = 4096
        val totalFrames = (sampleRate * seconds).toInt()
        var frame = 0L
        var remaining = totalFrames
        var block = AudioBlock(channelCount = 2, capacityFrames = chunkFrames)
        while (remaining > 0) {
            val frames = minOf(remaining, chunkFrames)
            block = AudioBlock(channelCount = 2, capacityFrames = frames)
            for (f in 0 until frames) {
                val v = amplitude * sin(2.0 * PI * 1000.0 * (frame + f) / sampleRate).toFloat()
                block.samples[f * 2] = v
                block.samples[f * 2 + 1] = v
            }
            block.setFrameCount(frames)
            proc.process(block)
            frame += frames
            remaining -= frames
        }
        return block
    }

    private fun peak(block: AudioBlock): Float {
        var p = 0f
        for (i in 0 until block.sampleCount) p = maxOf(p, abs(block.samples[i]))
        return p
    }
}
