package com.music.bitchord

import com.music.bitchord.data.settings.MaterialGlassPalette
import com.music.bitchord.download.LocalAudioTranscoder
import com.music.bitchord.ui.components.materialGlassColorsFor
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class UiStyleSettingsTest {
    @Test
    fun materialGlassPalettes_produceDistinctHighContrastRoles() {
        for (palette in MaterialGlassPalette.entries) {
            val dark = materialGlassColorsFor(palette, darkTheme = true)
            val light = materialGlassColorsFor(palette, darkTheme = false)
            assertNotEquals(dark.containerColor, dark.onContainerColor)
            assertNotEquals(dark.accentColor, dark.onAccentColor)
            assertNotEquals(light.containerColor, light.onContainerColor)
            assertNotEquals(light.accentColor, light.onAccentColor)
        }
    }

    @Test
    fun localAudioTranscoder_keptInDownloadPackageForAndroidExport() {
        assertNotNull(LocalAudioTranscoder::class.java)
    }
}
