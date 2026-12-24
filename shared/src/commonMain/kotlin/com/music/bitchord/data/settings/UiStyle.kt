package com.music.bitchord.data.settings

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Top-level selectable UI & liquid glass engine presets.
 *
 * Users can keep BitChord's existing frosted or Kyant0 Liquid Glass look, or
 * switch to the two new optical/expressive glass architectures inspired by:
 * - [GLASS_HQ]: iOS 26/27 Glass-HQ optical bevel refraction, high-luma tone
 *   compression, Regular/Clear presets, tint options, and interactive Flex physics.
 * - [MATERIAL_GLASS]: Material 3 Expressive + Liquid Glass (1.12x spring press,
 *   pill-to-squircle shape morphing, tonal expressive colors, and gooey metaball merge).
 */
enum class AppUiStyle(val label: String, val subtitle: String) {
    CLASSIC_FROST(
        label = "既存UI (標準フロスト)",
        subtitle = "これまでの標準デザインとフロストバー",
    ),
    CLASSIC_LIQUID_GLASS(
        label = "既存 Liquid Glass",
        subtitle = "従来の屈折ガラスバーとフローティング操作",
    ),
    GLASS_HQ(
        label = "Liquid Glass (Glass-HQ / iOS 26)",
        subtitle = "光学ベベル屈折・High-Lumaトーン圧縮・リム反射・柔軟傾き物理",
    ),
    MATERIAL_GLASS(
        label = "Material Glass (M3 Expressive)",
        subtitle = "M3E形状モーフ (丸↔角丸四角)・1.12xバネ押下・メタボール融合・トナルカラー",
    ),
    ;

    val usesLiquidGlassPipeline: Boolean
        get() = this != CLASSIC_FROST
}

/** Optical surface preset for [AppUiStyle.GLASS_HQ] matching Glass-HQ's Regular & Clear modes. */
enum class GlassHqMaterial(val label: String, val subtitle: String) {
    REGULAR(
        label = "Regular (標準)",
        subtitle = "すりガラス調の柔らかいぼかしと背景コントラスト保護",
    ),
    CLEAR(
        label = "Clear (クリア)",
        subtitle = "極薄ぼかし・強いベベル屈折・鮮明なエッジハイライト",
    ),
}

/** Glass tint preset for [AppUiStyle.GLASS_HQ], matching glassapp.dev/liquid-glass. */
enum class GlassHqTint(val label: String, val argb: Long) {
    NONE("ティントなし", 0x00000000L),
    BLUE("ブルー", 0xFF0A84FFL),
    PURPLE("パープル", 0xFFBF5AF2L),
    PINK("ピンク", 0xFFFF375FL),
    RED("レッド", 0xFFFF453AL),
    ORANGE("オレンジ", 0xFFFF9F0AL),
    GREEN("グリーン", 0xFF30D158L),
    YELLOW("イエロー", 0xFFFFD60AL),
}

/** Tonal color seed presets for [AppUiStyle.MATERIAL_GLASS] inspired by M3 Expressive + Material Kolor. */
enum class MaterialGlassPalette(val label: String, val subtitle: String, val seedArgb: Long?) {
    DYNAMIC_ARTWORK("テーマ連動", "現在のテーマに合わせた自然なトナルシェード", null),
    ARTWORK_ADAPTIVE("サムネ連動 (背景調和)", "再生中の曲ジャケット色から背景になじむガラスを配色", null),
    EXPRESSIVE_LAVENDER("ラベンダー", "Material Glass 公式風の柔らかい藤色トーン", 0xFF6750A4L),
    OCEAN_CYAN("オーシャン", "クリアなシアン〜ティール系", 0xFF006A6AL),
    ROSE_QUARTZ("ローズ", "温かみのあるピンク〜コーラル系", 0xFF984061L),
    FOREST_MINT("ミント", "落ち着いたセージ・ミントグリーン系", 0xFF2B6B46L),
    AMBER_GOLD("アンバー", "明るいゴールド〜キャメル系", 0xFF825500L),
    MONOCHROME("モノクロ", "彩度を抑えたシンプルなモノクロガラス", 0xFF5E5E62L),
}

/** Platform-neutral M3 Expressive tonal palette role values (ARGB ints). */
data class MaterialGlassTonalRoles(
    val containerArgb: Int,
    val onContainerArgb: Int,
    val accentArgb: Int,
    val onAccentArgb: Int,
    val rimArgb: Int,
)

/**
 * Generates background-harmonizing Material Glass tonal roles directly from a
 * track artwork's [dominantArgb] (for resting glass wash) and [vibrantArgb]
 * (for active accent pills / play button), preserving high text contrast.
 */
fun materialGlassTonalRolesFromArtwork(
    dominantArgb: Int,
    vibrantArgb: Int,
    darkTheme: Boolean,
): MaterialGlassTonalRoles {
    val (domH, domS, _) = argbToHsl(dominantArgb)
    val (vibH, vibS, _) = argbToHsl(vibrantArgb)
    val domNeutral = domS < 0.10f
    val vibNeutral = vibS < 0.10f
    val useAccentHueForContainer = domNeutral && !vibNeutral
    val containerHue = if (useAccentHueForContainer) vibH else domH
    val accentHue = if (vibNeutral && !domNeutral) domH else vibH

    return if (darkTheme) {
        val cSat = when {
            domNeutral && vibNeutral -> domS.coerceAtMost(0.06f)
            useAccentHueForContainer -> 0.24f
            else -> domS.coerceIn(0.24f, 0.56f)
        }
        val aSat = when {
            domNeutral && vibNeutral -> vibS.coerceAtMost(0.06f)
            vibNeutral -> domS.coerceIn(0.32f, 0.60f)
            else -> vibS.coerceIn(0.46f, 0.84f)
        }
        MaterialGlassTonalRoles(
            containerArgb = hslToArgb(containerHue, cSat, 0.23f),
            onContainerArgb = hslToArgb(containerHue, cSat.coerceAtMost(0.35f), 0.93f),
            accentArgb = hslToArgb(accentHue, aSat, 0.74f),
            onAccentArgb = hslToArgb(accentHue, aSat.coerceAtMost(0.55f), 0.14f),
            rimArgb = hslToArgb(accentHue, (aSat * 0.65f).coerceAtMost(0.58f), 0.88f),
        )
    } else {
        val cSat = when {
            domNeutral && vibNeutral -> domS.coerceAtMost(0.06f)
            useAccentHueForContainer -> 0.20f
            else -> domS.coerceIn(0.18f, 0.46f)
        }
        val aSat = when {
            domNeutral && vibNeutral -> vibS.coerceAtMost(0.06f)
            vibNeutral -> domS.coerceIn(0.28f, 0.55f)
            else -> vibS.coerceIn(0.42f, 0.76f)
        }
        MaterialGlassTonalRoles(
            containerArgb = hslToArgb(containerHue, cSat, 0.89f),
            onContainerArgb = hslToArgb(containerHue, cSat.coerceAtMost(0.50f), 0.14f),
            accentArgb = hslToArgb(accentHue, aSat, 0.38f),
            onAccentArgb = hslToArgb(accentHue, aSat.coerceAtMost(0.25f), 0.97f),
            rimArgb = hslToArgb(containerHue, cSat.coerceAtMost(0.48f), 0.46f),
        )
    }
}

/** Shared static palette definitions used across both Android chrome and Multiplatform player UI. */
fun materialGlassPresetTonalRoles(
    palette: MaterialGlassPalette,
    darkTheme: Boolean,
    artworkSeed: Pair<Int, Int>? = null,
): MaterialGlassTonalRoles = when (palette) {
    MaterialGlassPalette.ARTWORK_ADAPTIVE -> {
        if (artworkSeed != null) {
            materialGlassTonalRolesFromArtwork(artworkSeed.first, artworkSeed.second, darkTheme)
        } else if (darkTheme) {
            MaterialGlassTonalRoles(
                containerArgb = 0xFF334155.toInt(),
                onContainerArgb = 0xFFE2E8F0.toInt(),
                accentArgb = 0xFF93C5FD.toInt(),
                onAccentArgb = 0xFF0F172A.toInt(),
                rimArgb = 0xFFDBEAFE.toInt(),
            )
        } else {
            MaterialGlassTonalRoles(
                containerArgb = 0xFFDBEAFE.toInt(),
                onContainerArgb = 0xFF0F172A.toInt(),
                accentArgb = 0xFF2563EB.toInt(),
                onAccentArgb = 0xFFFFFFFF.toInt(),
                rimArgb = 0xFF2563EB.toInt(),
            )
        }
    }

    MaterialGlassPalette.DYNAMIC_ARTWORK,
    MaterialGlassPalette.EXPRESSIVE_LAVENDER -> if (darkTheme) {
        MaterialGlassTonalRoles(
            containerArgb = 0xFF4F378B.toInt(),
            onContainerArgb = 0xFFEADDFF.toInt(),
            accentArgb = 0xFFD0BCFF.toInt(),
            onAccentArgb = 0xFF381E72.toInt(),
            rimArgb = 0xFFEADDFF.toInt(),
        )
    } else {
        MaterialGlassTonalRoles(
            containerArgb = 0xFFEADDFF.toInt(),
            onContainerArgb = 0xFF21005D.toInt(),
            accentArgb = 0xFF6750A4.toInt(),
            onAccentArgb = 0xFFFFFFFF.toInt(),
            rimArgb = 0xFF6750A4.toInt(),
        )
    }

    MaterialGlassPalette.OCEAN_CYAN -> if (darkTheme) {
        MaterialGlassTonalRoles(
            containerArgb = 0xFF004F4F.toInt(),
            onContainerArgb = 0xFF9EF2F1.toInt(),
            accentArgb = 0xFF80D5D4.toInt(),
            onAccentArgb = 0xFF003737.toInt(),
            rimArgb = 0xFFA6F7F6.toInt(),
        )
    } else {
        MaterialGlassTonalRoles(
            containerArgb = 0xFFC2F0EF.toInt(),
            onContainerArgb = 0xFF002020.toInt(),
            accentArgb = 0xFF006A6A.toInt(),
            onAccentArgb = 0xFFFFFFFF.toInt(),
            rimArgb = 0xFF006A6A.toInt(),
        )
    }

    MaterialGlassPalette.ROSE_QUARTZ -> if (darkTheme) {
        MaterialGlassTonalRoles(
            containerArgb = 0xFF7D2948.toInt(),
            onContainerArgb = 0xFFFFD9E2.toInt(),
            accentArgb = 0xFFFFB1C8.toInt(),
            onAccentArgb = 0xFF5E1132.toInt(),
            rimArgb = 0xFFFFDCE5.toInt(),
        )
    } else {
        MaterialGlassTonalRoles(
            containerArgb = 0xFFFFD9E2.toInt(),
            onContainerArgb = 0xFF3E001D.toInt(),
            accentArgb = 0xFF984061.toInt(),
            onAccentArgb = 0xFFFFFFFF.toInt(),
            rimArgb = 0xFF984061.toInt(),
        )
    }

    MaterialGlassPalette.FOREST_MINT -> if (darkTheme) {
        MaterialGlassTonalRoles(
            containerArgb = 0xFF145234.toInt(),
            onContainerArgb = 0xFFADF4CA.toInt(),
            accentArgb = 0xFF91D7AF.toInt(),
            onAccentArgb = 0xFF00391F.toInt(),
            rimArgb = 0xFFBBF7D4.toInt(),
        )
    } else {
        MaterialGlassTonalRoles(
            containerArgb = 0xFFC5F7DA.toInt(),
            onContainerArgb = 0xFF002110.toInt(),
            accentArgb = 0xFF2B6B46.toInt(),
            onAccentArgb = 0xFFFFFFFF.toInt(),
            rimArgb = 0xFF2B6B46.toInt(),
        )
    }

    MaterialGlassPalette.AMBER_GOLD -> if (darkTheme) {
        MaterialGlassTonalRoles(
            containerArgb = 0xFF633F00.toInt(),
            onContainerArgb = 0xFFFFDDB3.toInt(),
            accentArgb = 0xFFFBB954.toInt(),
            onAccentArgb = 0xFF452B00.toInt(),
            rimArgb = 0xFFFFE4BE.toInt(),
        )
    } else {
        MaterialGlassTonalRoles(
            containerArgb = 0xFFFFE2B8.toInt(),
            onContainerArgb = 0xFF291800.toInt(),
            accentArgb = 0xFF825500.toInt(),
            onAccentArgb = 0xFFFFFFFF.toInt(),
            rimArgb = 0xFF825500.toInt(),
        )
    }

    MaterialGlassPalette.MONOCHROME -> if (darkTheme) {
        MaterialGlassTonalRoles(
            containerArgb = 0xFF3A3A3E.toInt(),
            onContainerArgb = 0xFFF4F4F6.toInt(),
            accentArgb = 0xFFE5E5EA.toInt(),
            onAccentArgb = 0xFF141416.toInt(),
            rimArgb = 0xFFFFFFFF.toInt(),
        )
    } else {
        MaterialGlassTonalRoles(
            containerArgb = 0xFFEAEAEF.toInt(),
            onContainerArgb = 0xFF161618.toInt(),
            accentArgb = 0xFF2C2C30.toInt(),
            onAccentArgb = 0xFFFFFFFF.toInt(),
            rimArgb = 0xFF3A3A3E.toInt(),
        )
    }
}

private fun argbToHsl(argb: Int): Triple<Float, Float, Float> {
    val r = ((argb shr 16) and 0xFF) / 255f
    val g = ((argb shr 8) and 0xFF) / 255f
    val b = (argb and 0xFF) / 255f
    val maxVal = max(r, max(g, b))
    val minVal = min(r, min(g, b))
    val l = (maxVal + minVal) * 0.5f
    if (maxVal == minVal) return Triple(0f, 0f, l)
    val d = maxVal - minVal
    val s = if (l > 0.5f) d / (2f - maxVal - minVal) else d / (maxVal + minVal)
    val hNorm = when (maxVal) {
        r -> ((g - b) / d + (if (g < b) 6f else 0f))
        g -> ((b - r) / d + 2f)
        else -> ((r - g) / d + 4f)
    }
    return Triple((hNorm * 60f).coerceIn(0f, 360f), s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
}

private fun hslToArgb(hueDeg: Float, sat: Float, light: Float): Int {
    val h = ((hueDeg % 360f) + 360f) % 360f
    val s = sat.coerceIn(0f, 1f)
    val l = light.coerceIn(0f, 1f)
    val c = (1f - abs(2f * l - 1f)) * s
    val x = c * (1f - abs((h / 60f) % 2f - 1f))
    val m = l - c * 0.5f
    val (r1, g1, b1) = when {
        h < 60f -> Triple(c, x, 0f)
        h < 120f -> Triple(x, c, 0f)
        h < 180f -> Triple(0f, c, x)
        h < 240f -> Triple(0f, x, c)
        h < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    val r = ((r1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val g = ((g1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val b = ((b1 + m) * 255f).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

/** Pure math helpers mirroring Glass-HQ's optical quarter-circle bevel & tone curves. */
object GlassHqOptical {
    /**
     * Exact Glass-HQ bevel curve:
     * `bend(depth, amount, height) = amount * (1 - sqrt((2 - s) * s))`
     * where `s = clamp(depth / height, 0, 1)`.
     */
    fun bend(depthPx: Float, amountPx: Float, heightPx: Float): Float {
        if (heightPx <= 0f) return 0f
        val s = (depthPx / heightPx).coerceIn(0f, 1f)
        val inner = ((2f - s) * s).coerceIn(0f, 1f)
        return amountPx * (1f - sqrt(inner))
    }

    fun bevelAmountPx(minSidePx: Float, clear: Boolean): Float {
        val factor = if (clear) 0.70f else 0.58f
        val cap = if (clear) 60f else 48f
        return -min(factor * minSidePx.coerceAtLeast(0f), cap)
    }

    fun bevelHeightPx(minSidePx: Float): Float =
        min(0.36f * minSidePx.coerceAtLeast(0f), 20f).coerceAtLeast(1f)

    fun bleedPx(minSidePx: Float): Float =
        (0.08f * minSidePx.coerceAtLeast(0f)).coerceIn(3f, 14f)

    /** Five-band progressive blur weights from Glass-HQ (shallow -> deep top/bottom edge). */
    val PROGRESSIVE_BAND_SHARES: List<Float> = listOf(0.0625f, 0.125f, 0.25f, 0.5f, 1.0f)
}

/** Pure geometry & spring math helpers mirroring Rahkeen/MaterialGlass (`PressShape` / `GlassShader`). */
object MaterialGlassGeometry {
    const val PRESS_SCALE: Float = 1.12f
    const val PRESS_RELEASE_THRESHOLD: Float = 0.75f
    const val TINT_ALPHA: Float = 0.72f
    const val MAX_GLASS_SHAPES: Int = 8

    private val CornerAnchors = listOf(
        32f to 8f,
        40f to 12f,
        56f to 16f,
        64f to 16f,
        96f to 20f,
        136f to 24f,
    )

    /**
     * Rahkeen's `PressShape.corner(height)`: steps/interpolates the morphed
     * pressed/active corner radius (dp) for any glass element height.
     */
    fun pressCornerDp(heightDp: Float): Float {
        if (heightDp <= CornerAnchors.first().first) return CornerAnchors.first().second
        if (heightDp >= CornerAnchors.last().first) return CornerAnchors.last().second
        for (i in 0 until CornerAnchors.lastIndex) {
            val (h0, c0) = CornerAnchors[i]
            val (h1, c1) = CornerAnchors[i + 1]
            if (heightDp <= h1) {
                val t = ((heightDp - h0) / (h1 - h0)).coerceIn(0f, 1f)
                return c0 + (c1 - c0) * t
            }
        }
        return CornerAnchors.last().second
    }

    /** Bell curve `4t(1 - t)` peaking mid-flight (0 at rest, 1 at midpoint). */
    fun travelMergeBell(progress: Float): Float =
        (4f * progress * (1f - progress)).coerceIn(0f, 1f)

    /** Polynomial smooth-max SDF union matching `GlassShader.kt`. */
    fun smoothUnion(a: Float, b: Float, k: Float): Float {
        if (k <= 0f) return maxOf(a, b)
        val h = (0.5f + 0.5f * (a - b) / k).coerceIn(0f, 1f)
        return (b * (1f - h) + a * h) + k * h * (1f - h)
    }

    /** Content fades out across the first `fadeEnd` (20%) of collapse and back in over the end of expansion. */
    fun expansionContentAlpha(collapse: Float, fadeEnd: Float = 0.2f): Float {
        if (fadeEnd <= 0f) return if (collapse <= 0f) 1f else 0f
        return (1f - collapse / fadeEnd).coerceIn(0f, 1f)
    }
}

/**
 * Resolves the active [AppUiStyle] cleanly from stored preferences, migrating legacy
 * `liquid_glass = true` preferences seamlessly into [AppUiStyle.CLASSIC_LIQUID_GLASS].
 */
fun resolveUiStyle(storedStyleName: String?, legacyLiquidGlass: Boolean): AppUiStyle {
    val parsed = storedStyleName?.let { name ->
        AppUiStyle.entries.firstOrNull { it.name == name }
    }
    return parsed ?: if (legacyLiquidGlass) AppUiStyle.CLASSIC_LIQUID_GLASS else AppUiStyle.CLASSIC_FROST
}
