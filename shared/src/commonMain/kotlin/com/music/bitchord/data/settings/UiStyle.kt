package com.music.bitchord.data.settings

import kotlin.math.min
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
    EXPRESSIVE_LAVENDER("ラベンダー", "Material Glass 公式風の柔らかい藤色トーン", 0xFF6750A4L),
    OCEAN_CYAN("オーシャン", "クリアなシアン〜ティール系", 0xFF006A6AL),
    ROSE_QUARTZ("ローズ", "温かみのあるピンク〜コーラル系", 0xFF984061L),
    FOREST_MINT("ミント", "落ち着いたセージ・ミントグリーン系", 0xFF2B6B46L),
    AMBER_GOLD("アンバー", "明るいゴールド〜キャメル系", 0xFF825500L),
    MONOCHROME("モノクロ", "彩度を抑えたシンプルなモノクロガラス", 0xFF5E5E62L),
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
