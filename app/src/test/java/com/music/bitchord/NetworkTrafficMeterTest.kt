package com.music.bitchord

import com.music.bitchord.data.NetworkTrafficMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkTrafficMeterTest {

    @Test
    fun `formatSpeed formats bytes, kilobytes, and megabytes cleanly`() {
        assertEquals("0B/s", NetworkTrafficMeter.formatSpeed(0L))
        assertEquals("512B/s", NetworkTrafficMeter.formatSpeed(512L))
        assertEquals("1KB/s", NetworkTrafficMeter.formatSpeed(1024L))
        assertEquals("250KB/s", NetworkTrafficMeter.formatSpeed(250L * 1024L))
        assertEquals("1.5MB/s", NetworkTrafficMeter.formatSpeed((1.5 * 1024 * 1024).toLong()))
    }

    @Test
    fun `formatBytes formats B, KB, MB, and GB cleanly`() {
        assertEquals("0B", NetworkTrafficMeter.formatBytes(0L))
        assertEquals("800B", NetworkTrafficMeter.formatBytes(800L))
        assertEquals("12KB", NetworkTrafficMeter.formatBytes(12L * 1024L))
        assertEquals("4.5MB", NetworkTrafficMeter.formatBytes((4.5 * 1024 * 1024).toLong()))
        assertEquals("1.25GB", NetworkTrafficMeter.formatBytes((1.25 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun `computeSample derives per-second speed and cumulative session bytes safely`() {
        val sample = NetworkTrafficMeter.computeSample(
            currentTotalBytes = 3_000_000L,
            baseTotalBytes = 1_000_000L,
            previousTotalBytes = 2_500_000L,
            elapsedMs = 1_000L,
        )
        assertTrue(sample.supported)
        assertEquals(500_000L, sample.bytesPerSec)
        assertEquals(2_000_000L, sample.sessionBytes)

        // Guard against counter rollback / negative deltas.
        val rolledBack = NetworkTrafficMeter.computeSample(
            currentTotalBytes = 100L,
            baseTotalBytes = 500L,
            previousTotalBytes = 500L,
            elapsedMs = 1_000L,
        )
        assertEquals(0L, rolledBack.bytesPerSec)
        assertEquals(0L, rolledBack.sessionBytes)
    }
}
