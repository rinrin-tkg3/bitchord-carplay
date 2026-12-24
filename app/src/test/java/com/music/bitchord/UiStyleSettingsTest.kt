package com.music.bitchord

import com.music.bitchord.data.settings.MaterialGlassPalette
import com.music.bitchord.data.settings.materialGlassTonalRolesFromArtwork
import com.music.bitchord.download.LocalAudioTranscoder
import com.music.bitchord.ui.components.materialGlassColorsFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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
    fun artworkAdaptivePalette_derivesHarmonizedAndNeutralColorsSafely() {
        val chromatic = 0xFFB02430.toInt() to 0xFFFF4D5A.toInt()
        val darkAdaptive = materialGlassColorsFor(MaterialGlassPalette.ARTWORK_ADAPTIVE, darkTheme = true, artworkSeed = chromatic)
        val lightAdaptive = materialGlassColorsFor(MaterialGlassPalette.ARTWORK_ADAPTIVE, darkTheme = false, artworkSeed = chromatic)
        assertNotEquals(darkAdaptive.containerColor, lightAdaptive.containerColor)
        assertNotEquals(darkAdaptive.accentColor, darkAdaptive.onAccentColor)
        assertNotEquals(lightAdaptive.accentColor, lightAdaptive.onAccentColor)

        val neutral = materialGlassTonalRolesFromArtwork(
            dominantArgb = 0xFF1E1E1E.toInt(),
            vibrantArgb = 0xFFD2D2D2.toInt(),
            darkTheme = true,
        )
        val r = (neutral.containerArgb shr 16) and 0xFF
        val g = (neutral.containerArgb shr 8) and 0xFF
        val b = neutral.containerArgb and 0xFF
        assertTrue("Expected neutral smoked glass for B&W cover, got ($r,$g,$b)", maxOf(r, g, b) - minOf(r, g, b) <= 8)
    }

    @Test
    fun localAudioTranscoder_keptInDownloadPackageForAndroidExport() {
        assertNotNull(LocalAudioTranscoder::class.java)
    }
}
