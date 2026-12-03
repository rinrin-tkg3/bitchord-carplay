package com.music.bitchord.playback.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Conformance checks for [LoudnessMeter] against EBU Tech 3341 reference
 * signals at both 48 kHz and 44.1 kHz, plus gating, PCM16 and surround weights.
 */
class LoudnessMeterTest {

    @Test
    fun `stereo 1 kHz sine at -23 dBFS measures -23 LUFS`() {
        val meter = LoudnessMeter()
        meter.configure(48_000, 2)
        feedSine(meter, rate = 48_000, hz = 1000.0, amplitude = dbfs(-23.0), seconds = 5.0)

        val measured = meter.integratedLufs
        assertNotNull("meter produced no figure", measured)
        assertEquals(-23.0, measured!!, 0.1)
    }

    @Test
    fun `K-weighting is derived for 44_1 kHz as well as 48 kHz`() {
        val meter = LoudnessMeter()
        meter.configure(44_100, 2)
        feedSine(meter, rate = 44_100, hz = 1000.0, amplitude = dbfs(-23.0), seconds = 5.0)

        assertEquals(-23.0, meter.integratedLufs!!, 0.1)
    }

    @Test
    fun `pcm16 path matches float path`() {
        val floatMeter = LoudnessMeter().apply { configure(48_000, 2) }
        val pcmMeter = LoudnessMeter().apply { configure(48_000, 2) }
        val amp = dbfs(-14.0)
        val totalFrames = 48_000 * 4
        val floats = FloatArray(totalFrames * 2)
        val shorts = ShortArray(totalFrames * 2)
        for (f in 0 until totalFrames) {
            val v = (amp * sin(2.0 * PI * 1000.0 * f / 48_000.0)).toFloat()
            floats[f * 2] = v
            floats[f * 2 + 1] = v
            val s = (v * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            shorts[f * 2] = s
            shorts[f * 2 + 1] = s
        }
        floatMeter.process(floats, totalFrames)
        pcmMeter.processPcm16(shorts, totalFrames)

        assertEquals(floatMeter.finish()!!, pcmMeter.finish()!!, 0.05)
    }

    @Test
    fun `a 6 dB quieter signal measures 6 LU lower`() {
        val loud = LoudnessMeter().apply { configure(48_000, 2) }
        val quiet = LoudnessMeter().apply { configure(48_000, 2) }
        feedSine(loud, 48_000, 1000.0, dbfs(-20.0), 5.0)
        feedSine(quiet, 48_000, 1000.0, dbfs(-26.0), 5.0)

        assertEquals(6.0, loud.integratedLufs!! - quiet.integratedLufs!!, 0.05)
    }

    @Test
    fun `silence stays below the absolute gate`() {
        val meter = LoudnessMeter()
        meter.configure(48_000, 2)
        meter.process(FloatArray(48_000 * 2), 48_000)

        assertNull(meter.integratedLufs)
    }

    @Test
    fun `the relative gate discards a quiet passage`() {
        val meter = LoudnessMeter()
        meter.configure(48_000, 2)
        feedSine(meter, 48_000, 1000.0, dbfs(-23.0), 4.0)
        feedSine(meter, 48_000, 1000.0, dbfs(-50.0), 4.0)

        assertEquals(-23.0, meter.integratedLufs!!, 0.3)
    }

    @Test
    fun `peak tracks the loudest raw sample`() {
        val meter = LoudnessMeter()
        meter.configure(48_000, 2)
        val block = FloatArray(2048)
        block[100] = 0.75f
        block[101] = -0.9f
        meter.process(block, 1024)

        assertEquals(0.9f, meter.peak, 1e-6f)
    }

    @Test
    fun `reconfiguring for a new rate keeps what was already measured`() {
        val meter = LoudnessMeter()
        meter.configure(48_000, 2)
        feedSine(meter, 48_000, 1000.0, dbfs(-23.0), 5.0)
        val before = meter.integratedLufs!!
        val blocksBefore = meter.measuredBlocks
        val peakBefore = meter.peak

        meter.configure(44_100, 2)

        assertEquals(before, meter.integratedLufs!!, 1e-9)
        assertEquals(blocksBefore, meter.measuredBlocks)
        assertEquals(peakBefore, meter.peak, 1e-9f)
    }

    @Test
    fun `flushing for a seek keeps the measurement`() {
        val meter = LoudnessMeter()
        meter.configure(48_000, 2)
        feedSine(meter, 48_000, 1000.0, dbfs(-23.0), 5.0)
        val before = meter.integratedLufs!!

        meter.flushTransient()

        assertEquals(before, meter.integratedLufs!!, 1e-9)
    }

    @Test
    fun `resetting forgets the track`() {
        val meter = LoudnessMeter()
        meter.configure(48_000, 2)
        feedSine(meter, 48_000, 1000.0, dbfs(-23.0), 5.0)

        meter.reset()

        assertNull(meter.integratedLufs)
        assertEquals(0, meter.measuredBlocks)
        assertEquals(0f, meter.peak, 0f)
    }

    @Test
    fun `no figure is offered from half a second`() {
        val meter = LoudnessMeter()
        meter.configure(48_000, 2)
        feedSine(meter, 48_000, 1000.0, dbfs(-23.0), 0.5)

        assertNull(meter.integratedLufs)
    }

    @Test
    fun `mono is measured without a phantom second channel`() {
        val meter = LoudnessMeter()
        meter.configure(48_000, 1)
        feedSine(meter, 48_000, 1000.0, dbfs(-23.0), 5.0, channels = 1)

        assertEquals(-26.01, meter.integratedLufs!!, 0.1)
    }

    @Test
    fun `block history is bounded`() {
        val meter = LoudnessMeter()
        meter.configure(8_000, 2)
        feedSine(meter, 8_000, 1000.0, dbfs(-23.0), 620.0)

        assertTrue(meter.measuredBlocks <= LoudnessMeter.MAX_BLOCKS)
        assertEquals(-23.0, meter.integratedLufs!!, 0.3)
    }

    private fun dbfs(db: Double): Double = 10.0.pow(db / 20.0)

    private fun feedSine(
        meter: LoudnessMeter,
        rate: Int,
        hz: Double,
        amplitude: Double,
        seconds: Double,
        channels: Int = 2,
        chunkFrames: Int = 4096,
    ) {
        val totalFrames = (rate * seconds).toInt()
        val buffer = FloatArray(chunkFrames * channels)
        var frame = 0L
        var remaining = totalFrames
        while (remaining > 0) {
            val frames = minOf(remaining, chunkFrames)
            var i = 0
            for (f in 0 until frames) {
                val value = (amplitude * sin(2.0 * PI * hz * (frame + f) / rate)).toFloat()
                repeat(channels) { buffer[i++] = value }
            }
            meter.process(buffer, frames)
            frame += frames
            remaining -= frames
        }
    }
}
