package com.music.bitchord.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiStyleTest {
    @Test
    fun resolveUiStyle_migratesLegacyAndUnknown() {
        assertEquals(AppUiStyle.CLASSIC_FROST, resolveUiStyle(null, legacyLiquidGlass = false))
        assertEquals(AppUiStyle.CLASSIC_LIQUID_GLASS, resolveUiStyle(null, legacyLiquidGlass = true))
        assertEquals(AppUiStyle.GLASS_HQ, resolveUiStyle("GLASS_HQ", legacyLiquidGlass = false))
        assertEquals(AppUiStyle.MATERIAL_GLASS, resolveUiStyle("MATERIAL_GLASS", legacyLiquidGlass = true))
        assertEquals(AppUiStyle.CLASSIC_LIQUID_GLASS, resolveUiStyle("NON_EXISTENT", legacyLiquidGlass = true))
    }

    @Test
    fun usesLiquidGlassPipeline_matchesExpectation() {
        assertFalse(AppUiStyle.CLASSIC_FROST.usesLiquidGlassPipeline)
        assertTrue(AppUiStyle.CLASSIC_LIQUID_GLASS.usesLiquidGlassPipeline)
        assertTrue(AppUiStyle.GLASS_HQ.usesLiquidGlassPipeline)
        assertTrue(AppUiStyle.MATERIAL_GLASS.usesLiquidGlassPipeline)
    }

    @Test
    fun glassHqOptical_bevelCurveBoundsAndMonotonicity() {
        val amount = -40f
        val height = 20f
        assertEquals(-40f, GlassHqOptical.bend(0f, amount, height), 1e-4f)
        assertEquals(0f, GlassHqOptical.bend(height, amount, height), 1e-4f)
        val mid = GlassHqOptical.bend(height * 0.5f, amount, height)
        assertTrue("mid bevel ($mid) must lie strictly between -40 and 0", mid > -40f && mid < 0f)

        val clearAmount = GlassHqOptical.bevelAmountPx(100f, clear = true)
        val regularAmount = GlassHqOptical.bevelAmountPx(100f, clear = false)
        assertTrue("Clear bevel magnitude must exceed Regular bevel magnitude", clearAmount < regularAmount)
        assertEquals(20f, GlassHqOptical.bevelHeightPx(100f), 1e-4f)
    }

    @Test
    fun materialGlassGeometry_anchorsAndMergeBell() {
        assertEquals(8f, MaterialGlassGeometry.pressCornerDp(32f), 1e-4f)
        assertEquals(12f, MaterialGlassGeometry.pressCornerDp(40f), 1e-4f)
        assertEquals(16f, MaterialGlassGeometry.pressCornerDp(56f), 1e-4f)
        assertEquals(20f, MaterialGlassGeometry.pressCornerDp(96f), 1e-4f)
        assertEquals(24f, MaterialGlassGeometry.pressCornerDp(136f), 1e-4f)
        assertEquals(10f, MaterialGlassGeometry.pressCornerDp(36f), 1e-4f)

        assertEquals(0f, MaterialGlassGeometry.travelMergeBell(0f), 1e-5f)
        assertEquals(1f, MaterialGlassGeometry.travelMergeBell(0.5f), 1e-5f)
        assertEquals(0f, MaterialGlassGeometry.travelMergeBell(1f), 1e-5f)

        val hardUnion = MaterialGlassGeometry.smoothUnion(0f, 0f, 0f)
        val gooUnion = MaterialGlassGeometry.smoothUnion(0f, 0f, 20f)
        assertEquals(0f, hardUnion, 1e-5f)
        assertEquals(5f, gooUnion, 1e-4f)
    }
}
