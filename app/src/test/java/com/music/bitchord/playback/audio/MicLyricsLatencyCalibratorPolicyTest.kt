package com.music.bitchord.playback.audio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicLyricsLatencyCalibratorPolicyTest {

    @After
    fun tearDown() {
        UnsyncedLyricsAudioAligner.resetVisibleSurfacesForTest()
    }

    @Test
    fun `android auto enables mic sync automatically even when master toggle is off and bluetooth is disconnected`() {
        val allowed = MicLyricsLatencyCalibrator.evaluateAutoSyncAllowed(
            masterEnabled = false,
            carConnected = true,
            carSessionDisabledByUser = false,
            bluetoothConnected = false,
            activeDeviceKey = MicLyricsLatencyCalibrator.ANDROID_AUTO_DEVICE_KEY,
            deviceEnabledLookup = { true },
        )
        assertTrue(allowed)
    }

    @Test
    fun `android auto respects user disabling sync for current session`() {
        val allowed = MicLyricsLatencyCalibrator.evaluateAutoSyncAllowed(
            masterEnabled = false,
            carConnected = true,
            carSessionDisabledByUser = true,
            bluetoothConnected = true,
            activeDeviceKey = MicLyricsLatencyCalibrator.ANDROID_AUTO_DEVICE_KEY,
            deviceEnabledLookup = { true },
        )
        assertFalse(allowed)
    }

    @Test
    fun `android auto respects per-device toggle when android auto is explicitly turned off`() {
        val allowed = MicLyricsLatencyCalibrator.evaluateAutoSyncAllowed(
            masterEnabled = true,
            carConnected = true,
            carSessionDisabledByUser = false,
            bluetoothConnected = true,
            activeDeviceKey = MicLyricsLatencyCalibrator.ANDROID_AUTO_DEVICE_KEY,
            deviceEnabledLookup = { key -> key != MicLyricsLatencyCalibrator.ANDROID_AUTO_DEVICE_KEY },
        )
        assertFalse(allowed)
    }

    @Test
    fun `android auto takes priority even when a paired bluetooth headset is toggled off`() {
        val allowed = MicLyricsLatencyCalibrator.evaluateAutoSyncAllowed(
            masterEnabled = true,
            carConnected = true,
            carSessionDisabledByUser = false,
            bluetoothConnected = true,
            activeDeviceKey = MicLyricsLatencyCalibrator.ANDROID_AUTO_DEVICE_KEY,
            deviceEnabledLookup = { key -> key == MicLyricsLatencyCalibrator.ANDROID_AUTO_DEVICE_KEY },
        )
        assertTrue(allowed)
    }

    @Test
    fun `without android auto bluetooth requires master toggle and enabled device`() {
        assertFalse(
            MicLyricsLatencyCalibrator.evaluateAutoSyncAllowed(
                masterEnabled = false,
                carConnected = false,
                carSessionDisabledByUser = false,
                bluetoothConnected = true,
                activeDeviceKey = "Car Audio",
                deviceEnabledLookup = { true },
            ),
        )
        assertFalse(
            MicLyricsLatencyCalibrator.evaluateAutoSyncAllowed(
                masterEnabled = true,
                carConnected = false,
                carSessionDisabledByUser = false,
                bluetoothConnected = false,
                activeDeviceKey = null,
                deviceEnabledLookup = { true },
            ),
        )
        assertFalse(
            MicLyricsLatencyCalibrator.evaluateAutoSyncAllowed(
                masterEnabled = true,
                carConnected = false,
                carSessionDisabledByUser = false,
                bluetoothConnected = true,
                activeDeviceKey = "Earbuds",
                deviceEnabledLookup = { false },
            ),
        )
        assertTrue(
            MicLyricsLatencyCalibrator.evaluateAutoSyncAllowed(
                masterEnabled = true,
                carConnected = false,
                carSessionDisabledByUser = false,
                bluetoothConnected = true,
                activeDeviceKey = "Car Audio",
                deviceEnabledLookup = { true },
            ),
        )
    }

    @Test
    fun `unsynced lyrics aligner ref-counts Now Playing strip and Lyrics panel surfaces safely`() {
        UnsyncedLyricsAudioAligner.resetVisibleSurfacesForTest()
        assertEquals(0, UnsyncedLyricsAudioAligner.visibleSurfaceCountForTest())

        // Now Playing lyric strip mounts
        UnsyncedLyricsAudioAligner.setLyricsPanelVisible(true)
        assertEquals(1, UnsyncedLyricsAudioAligner.visibleSurfaceCountForTest())

        // Lyrics tab opens before strip disposes
        UnsyncedLyricsAudioAligner.setLyricsPanelVisible(true)
        assertEquals(2, UnsyncedLyricsAudioAligner.visibleSurfaceCountForTest())

        // Now Playing lyric strip disposes while Lyrics tab remains open
        UnsyncedLyricsAudioAligner.setLyricsPanelVisible(false)
        assertEquals(1, UnsyncedLyricsAudioAligner.visibleSurfaceCountForTest())

        // Lyrics tab closes
        UnsyncedLyricsAudioAligner.setLyricsPanelVisible(false)
        assertEquals(0, UnsyncedLyricsAudioAligner.visibleSurfaceCountForTest())

        // Extra false call never goes negative
        UnsyncedLyricsAudioAligner.setLyricsPanelVisible(false)
        assertEquals(0, UnsyncedLyricsAudioAligner.visibleSurfaceCountForTest())
    }
}
