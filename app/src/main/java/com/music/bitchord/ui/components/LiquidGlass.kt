/*
 * The glass rendering itself is Kyant0/backdrop (Apache-2.0), vendored at
 * [com.music.bitchord.ui.components.backdrop] — see that package for the
 * upstream attribution. This file is the integration glue, adapted from
 * EchoMusicApp/Echo-Music's GlassEffectConfig/Modifier.liquidGlass
 * (GPL-3.0), cut down from Echo's full per-component/vibrancy-slider config
 * to the single on/off switch BitChord exposes in Settings. It is used by the
 * floating nav bar and, while enabled, the app-wide floating top controls.
 */
package com.music.bitchord.ui.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.AppUiStyle
import com.music.bitchord.data.settings.GlassHqMaterial
import com.music.bitchord.data.settings.GlassHqTint
import com.music.bitchord.ui.components.backdrop.Backdrop
import com.music.bitchord.ui.components.backdrop.backdrops.LayerBackdrop
import com.music.bitchord.ui.components.backdrop.drawBackdrop
import com.music.bitchord.ui.components.backdrop.effects.blur
import com.music.bitchord.ui.components.backdrop.effects.colorControls
import com.music.bitchord.ui.components.backdrop.effects.glassHqLens
import com.music.bitchord.ui.components.backdrop.effects.lens
import com.music.bitchord.ui.components.backdrop.highlight.Highlight
import com.music.bitchord.ui.components.backdrop.highlight.HighlightElement
import com.music.bitchord.ui.components.backdrop.highlight.HighlightStyle
import com.music.bitchord.ui.components.backdrop.internal.ShapeProvider
import com.music.bitchord.ui.components.backdrop.shadow.Shadow

/** Whether the liquid glass nav bar is turned on — see [AppSettings.liquidGlass]. */
val LocalLiquidGlassEnabled = staticCompositionLocalOf { false }

/** The backdrop content (app UI) that a liquid glass surface samples from. */
val LocalAppBackdrop = staticCompositionLocalOf<Backdrop> { error("No AppBackdrop provided") }

/**
 * Where a [liquidGlass] surface composed under it also records the glass it
 * draws — the sampled, blurred and tinted backdrop, without its rim or shadow —
 * so a lens above it can refract that surface rather than the page behind it.
 * The tab bar's travelling selection pill is the one reader; see
 * [com.music.bitchord.ui.components.floatingtabbar.GlassSelectionPill].
 */
internal val LocalGlassExport = compositionLocalOf<LayerBackdrop?> { null }

/**
 * The backdrop blur pipeline requires [android.graphics.RenderEffect] on a
 * [android.graphics.RenderNode], available from Android 12 (API 31).
 */
fun isGlassSupported(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= Build.VERSION_CODES.S

/** Apple-matched defaults (Echo's GlassEffectConfig()), fixed rather than user sliders. */
private const val VIBRANCY = 1f
private const val BLUR_RADIUS_DP = 8f
private const val LENS_HEIGHT = 0.5f
private const val LENS_AMOUNT = 0.5f
private const val LENS_MAX_DP = 48f
private const val SURFACE_OPACITY = 0.4f

/**
 * Resolution fraction the glass surface records and processes its backdrop at.
 *
 * A third, which is what Echo's `glassResolutionScale` comes to at this blur
 * radius. It was briefly raised to a half while the sharp-text bug was being
 * chased — wrongly, as it turned out: the cause was a transparent backdrop, not
 * the resample (see MainActivity's `paintBackdrop`). A third is nine times fewer
 * pixels than full resolution through the colour matrix, the blur and the lens
 * shader, on as many as six surfaces at once in the middle of a fold, and the
 * blur is what hides the upscale.
 */
private const val GLASS_RESOLUTION_SCALE = 0.33f

/**
 * The blur and resolution under [AppSettings.glassPerformance]. With no lens to
 * bend what is behind it, the frost alone has to break up a page's text, so it
 * is twice the radius — and that wider blur hides a smaller recording, which
 * takes the surface from about 11% of its pixels to about 6%.
 */
private const val FROST_BLUR_RADIUS_DP = 16f
private const val FROST_RESOLUTION_SCALE = 0.25f

/**
 * The hairline along a bar's edge, and what stands in for the glass rim
 * wherever the glass itself is not drawn.
 *
 * A surface filled with the theme's own `surface` colour has no edge of its own
 * against a dark page — it is the same near-black the page is. The glass gets
 * its edge from [Highlight], and this is that edge for everything that does not.
 */
internal val GLASS_EDGE_WIDTH = 0.5.dp
internal val GLASS_EDGE_COLOR = Color.White.copy(alpha = 0.10f)

/**
 * Icon and label colour for content sitting on a glass surface.
 *
 * Glass shows whatever is behind it rather than the theme's surface colour, so
 * the usual onSurface greys have nothing dependable to sit against. Pure black
 * or white off the theme's luminance is the only tint that holds against
 * arbitrary artwork, and it is what Echo's own glass nav bar uses.
 */
@Composable
fun glassContentColor(): Color {
    val uiStyle = LocalAppUiStyle.current
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() <= 0.5f
    return when (uiStyle) {
        AppUiStyle.MATERIAL_GLASS -> rememberMaterialGlassColors(darkTheme = darkTheme).onContainerColor
        AppUiStyle.GLASS_HQ -> {
            val tint = LocalGlassHqTint.current
            if (darkTheme || tint != GlassHqTint.NONE) Color.White else Color.Black
        }
        else -> if (!darkTheme) Color.Black else Color.White
    }
}

/**
 * Selected-tab indicator colour for a glass surface: white in both themes for
 * standard/Glass-HQ, or M3 Expressive tonal accent in Material Glass.
 */
@Composable
fun glassIndicatorColor(): Color {
    val uiStyle = LocalAppUiStyle.current
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() <= 0.5f
    return when (uiStyle) {
        AppUiStyle.MATERIAL_GLASS -> {
            val colors = rememberMaterialGlassColors(darkTheme = darkTheme)
            colors.accentColor.copy(alpha = if (darkTheme) 0.34f else 0.24f)
        }
        AppUiStyle.GLASS_HQ -> {
            val isClear = LocalGlassHqMaterial.current == GlassHqMaterial.CLEAR
            if (!darkTheme && LocalGlassHqTint.current == GlassHqTint.NONE) {
                Color.White.copy(alpha = if (isClear) 0.42f else 0.56f)
            } else {
                Color.White.copy(alpha = if (isClear) 0.22f else 0.16f)
            }
        }
        else -> if (!darkTheme) {
            Color.White.copy(alpha = 0.5f)
        } else {
            Color.White.copy(alpha = DARK_INDICATOR_OPACITY)
        }
    }
}

/** The selected tab's pill in dark theme, a step whiter than the bar. */
private const val DARK_INDICATOR_OPACITY = 0.14f

/**
 * A lightweight visual match for liquid glass over a stable background.
 *
 * Adapts smoothly across [AppUiStyle.CLASSIC_LIQUID_GLASS], [AppUiStyle.GLASS_HQ],
 * and [AppUiStyle.MATERIAL_GLASS] without capturing the whole page backdrop.
 */
@Composable
fun Modifier.lightweightLiquidGlass(
    shape: CornerBasedShape,
    fallbackColor: Color,
): Modifier {
    val useGlass = LocalLiquidGlassEnabled.current && isGlassSupported()
    val uiStyle = LocalAppUiStyle.current
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() <= 0.5f
    val glassHqMaterial = LocalGlassHqMaterial.current
    val glassHqTint = LocalGlassHqTint.current
    val mgColors = if (uiStyle == AppUiStyle.MATERIAL_GLASS) {
        rememberMaterialGlassColors(darkTheme = darkTheme)
    } else {
        null
    }

    val fillColor = when {
        !useGlass -> fallbackColor
        uiStyle == AppUiStyle.MATERIAL_GLASS && mgColors != null ->
            androidx.compose.ui.graphics.lerp(mgColors.containerColor, mgColors.rimColor, 0.25f)
                .copy(alpha = if (darkTheme) 0.28f else 0.44f)
        uiStyle == AppUiStyle.GLASS_HQ -> {
            val base = if (!darkTheme) Color(0xFFFAFAFA) else Color(0xFF141519)
            val tintAlpha = if (glassHqMaterial == GlassHqMaterial.CLEAR) 0.18f else 0.44f
            if (glassHqTint != GlassHqTint.NONE) Color(glassHqTint.argb).copy(alpha = 0.28f)
            else base.copy(alpha = tintAlpha)
        }
        else -> {
            val base = if (!darkTheme) Color(0xFFFAFAFA) else Color(0xFF121212)
            base.copy(alpha = SURFACE_OPACITY)
        }
    }
    val shapeProvider = ShapeProvider { shape }
    val highlight = when (uiStyle) {
        AppUiStyle.GLASS_HQ -> Highlight(
            width = 0.75.dp,
            alpha = if (glassHqMaterial == GlassHqMaterial.CLEAR) 0.92f else 0.68f,
            style = HighlightStyle.GlassHq(isClear = glassHqMaterial == GlassHqMaterial.CLEAR),
        )
        AppUiStyle.MATERIAL_GLASS -> Highlight(
            width = 0.7.dp,
            alpha = 0.85f,
            style = HighlightStyle.Default(color = mgColors?.rimColor?.copy(alpha = 0.55f) ?: Color.White.copy(alpha = 0.5f)),
        )
        else -> Highlight.Default
    }

    return clip(shape)
        .background(color = fillColor, shape = shape)
        .then(
            if (useGlass) {
                HighlightElement(
                    shapeProvider = shapeProvider,
                    highlight = { highlight },
                )
            } else {
                Modifier
            },
        )
        .border(GLASS_EDGE_WIDTH, GLASS_EDGE_COLOR, shape)
}

/**
 * Just the rim of liquid glass — the directional [Highlight] that catches the
 * light along a glass edge — for a control that keeps its own fill.
 */
@Composable
fun Modifier.liquidGlassRim(shape: CornerBasedShape): Modifier {
    if (!LocalLiquidGlassEnabled.current || !isGlassSupported()) return this
    val uiStyle = LocalAppUiStyle.current
    val glassHqMaterial = LocalGlassHqMaterial.current
    val mgColors = if (uiStyle == AppUiStyle.MATERIAL_GLASS) rememberMaterialGlassColors() else null
    val shapeProvider = remember(shape) { ShapeProvider { shape } }
    val highlight = when (uiStyle) {
        AppUiStyle.GLASS_HQ -> Highlight(
            width = 0.75.dp,
            alpha = if (glassHqMaterial == GlassHqMaterial.CLEAR) 0.92f else 0.72f,
            style = HighlightStyle.GlassHq(isClear = glassHqMaterial == GlassHqMaterial.CLEAR),
        )
        AppUiStyle.MATERIAL_GLASS -> Highlight(
            width = 0.75.dp,
            alpha = 0.9f,
            style = HighlightStyle.Default(color = mgColors?.rimColor?.copy(alpha = 0.6f) ?: Color.White.copy(alpha = 0.5f)),
        )
        else -> Highlight.Default
    }
    return then(
        HighlightElement(
            shapeProvider = shapeProvider,
            highlight = { highlight },
        ),
    )
}

/**
 * Renders this composable as a liquid glass surface sampling [LocalAppBackdrop],
 * dispatching across the active [AppUiStyle]:
 * - [AppUiStyle.CLASSIC_LIQUID_GLASS]: BitChord's original Kyant0/Echo glass.
 * - [AppUiStyle.GLASS_HQ]: Glass-HQ optical bevel curve, Regular/Clear presets,
 *   tint, high-luma tone compression, 2-lobe rim, and optional interactive Flex physics.
 * - [AppUiStyle.MATERIAL_GLASS]: Material 3 Expressive tonal glass tint + convex
 *   refraction/aberration bevel + 45° Fresnel highlight.
 */
@Composable
fun Modifier.liquidGlass(
    shape: CornerBasedShape,
    /** Drawn over the glass in place of the theme's default tint, when set. */
    surfaceTint: Color? = null,
    flexState: GlassHqFlexState? = null,
): Modifier {
    if (!isGlassSupported()) return this
    val reduceDynamicBlur by AppSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
    val uiStyle = LocalAppUiStyle.current
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() <= 0.5f
    if (reduceDynamicBlur) {
        val mgColors = if (uiStyle == AppUiStyle.MATERIAL_GLASS) rememberMaterialGlassColors(darkTheme = darkTheme) else null
        val solidColor = when (uiStyle) {
            AppUiStyle.MATERIAL_GLASS -> mgColors?.containerColor ?: MaterialTheme.colorScheme.surface
            else -> MaterialTheme.colorScheme.surface
        }
        return background(solidColor, shape)
            .border(GLASS_EDGE_WIDTH, GLASS_EDGE_COLOR, shape)
    }
    val glassPerformance by AppSettings.glassPerformance.collectAsStateWithLifecycle()
    val glassHqMaterial = LocalGlassHqMaterial.current
    val glassHqTint = LocalGlassHqTint.current
    val backdrop = LocalAppBackdrop.current
    val exportedBackdrop = LocalGlassExport.current
    val density = LocalDensity.current

    when (uiStyle) {
        AppUiStyle.GLASS_HQ -> {
            val isClear = glassHqMaterial == GlassHqMaterial.CLEAR
            val resolutionScale = when {
                glassPerformance -> FROST_RESOLUTION_SCALE
                isClear -> 0.70f
                else -> 0.45f
            }
            val blurRadiusDp = when {
                glassPerformance -> FROST_BLUR_RADIUS_DP
                isClear -> 1.0f
                else -> 5.5f
            }
            val blurPx = with(density) { blurRadiusDp.dp.toPx() } * resolutionScale
            val lensHeightPx = with(density) { 16.dp.toPx() } * resolutionScale
            val lensAmountPx = with(density) { (if (isClear) 24.dp else 18.dp).toPx() } * resolutionScale
            val tintColor = if (glassHqTint == GlassHqTint.NONE) {
                Color.Transparent
            } else {
                Color(glassHqTint.argb).copy(alpha = if (isClear) 0.20f else 0.28f)
            }
            val surfaceOverlay = surfaceTint ?: if (glassPerformance) {
                val base = if (!darkTheme) Color(0xFFFAFAFA) else Color(0xFF141519)
                base.copy(alpha = if (isClear) 0.20f else 0.44f)
            } else {
                Color.Transparent
            }
            val pointerRaw = flexState?.pointerPosPx
            val pointerScaled = pointerRaw?.let { it * resolutionScale }
            val press = flexState?.pressProgress ?: 0f

            return drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    blur(blurPx)
                    if (!glassPerformance && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        glassHqLens(
                            isClear = isClear,
                            isDark = darkTheme,
                            tintColor = tintColor,
                            pointerPosPx = pointerScaled,
                            pressAmount = press,
                        )
                    } else if (!glassPerformance) {
                        colorControls(saturation = if (isClear) 1.35f else 1.18f)
                        lens(
                            refractionHeight = lensHeightPx,
                            refractionAmount = lensAmountPx,
                            depthEffect = true,
                            chromaticAberration = true,
                        )
                    }
                },
                highlight = {
                    Highlight(
                        width = 0.75.dp,
                        alpha = if (isClear) 0.94f else 0.72f,
                        style = HighlightStyle.GlassHq(
                            isClear = isClear,
                            pointerPosPx = pointerRaw,
                            pressAmount = press,
                        ),
                    )
                },
                shadow = {
                    Shadow(
                        radius = if (isClear) 14.dp else 18.dp,
                        offset = DpOffset(0.dp, 3.dp),
                        color = Color.Black.copy(alpha = if (isClear) 0.16f else 0.22f),
                    )
                },
                onDrawSurface = {
                    if (surfaceOverlay.alpha > 0f) {
                        drawRect(color = surfaceOverlay, size = size)
                    }
                },
                exportedBackdrop = exportedBackdrop,
                backdropScale = resolutionScale,
            )
        }

        AppUiStyle.MATERIAL_GLASS -> {
            val mgColors = rememberMaterialGlassColors(darkTheme = darkTheme)
            val resolutionScale = if (glassPerformance) FROST_RESOLUTION_SCALE else 0.42f
            val blurRadiusDp = if (glassPerformance) FROST_BLUR_RADIUS_DP else 2.5f
            val blurPx = with(density) { blurRadiusDp.dp.toPx() } * resolutionScale
            val lensHeightPx = with(density) { 18.dp.toPx() } * resolutionScale
            val lensAmountPx = with(density) { 26.dp.toPx() } * resolutionScale
            val surfaceOverlay = surfaceTint ?: androidx.compose.ui.graphics.lerp(
                mgColors.containerColor,
                mgColors.rimColor,
                0.25f,
            ).copy(
                alpha = if (darkTheme) 0.28f else 0.44f,
            )

            return drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    colorControls(saturation = 1.42f)
                    blur(blurPx)
                    if (!glassPerformance && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        lens(
                            refractionHeight = lensHeightPx,
                            refractionAmount = lensAmountPx,
                            depthEffect = true,
                            chromaticAberration = true,
                        )
                    }
                },
                highlight = {
                    Highlight(
                        width = 0.8.dp,
                        alpha = 0.92f,
                        style = HighlightStyle.Default(
                            color = mgColors.rimColor.copy(alpha = 0.65f),
                            angle = 45f,
                            falloff = 1.35f,
                        ),
                    )
                },
                shadow = {
                    Shadow(
                        radius = 16.dp,
                        offset = DpOffset(0.dp, 3.dp),
                        color = mgColors.containerColor.copy(alpha = 0.30f),
                    )
                },
                onDrawSurface = {
                    drawRect(color = surfaceOverlay, size = size)
                },
                exportedBackdrop = exportedBackdrop,
                backdropScale = resolutionScale,
            )
        }

        else -> {
            val resolutionScale = if (glassPerformance) FROST_RESOLUTION_SCALE else GLASS_RESOLUTION_SCALE
            val blurRadiusDp = if (glassPerformance) FROST_BLUR_RADIUS_DP else BLUR_RADIUS_DP
            val blurPx = with(density) { blurRadiusDp.dp.toPx() } * resolutionScale
            val lensHeightPx = with(density) { (LENS_HEIGHT * LENS_MAX_DP).dp.toPx() } * resolutionScale
            val lensAmountPx = with(density) { (LENS_AMOUNT * LENS_MAX_DP).dp.toPx() } * resolutionScale
            val themeTint = if (!darkTheme) {
                Color(0xFFFAFAFA)
            } else {
                Color(0xFF121212)
            }
            val surfaceTintColor = surfaceTint ?: themeTint.copy(alpha = SURFACE_OPACITY)

            return drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    colorControls(saturation = 1f + 0.5f * VIBRANCY)
                    blur(blurPx)
                    if (!glassPerformance && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        lens(
                            refractionHeight = lensHeightPx,
                            refractionAmount = lensAmountPx,
                            depthEffect = true,
                            chromaticAberration = true,
                        )
                    }
                },
                highlight = { Highlight.Default },
                shadow = { Shadow.Default },
                onDrawSurface = {
                    drawRect(color = surfaceTintColor, size = size)
                },
                exportedBackdrop = exportedBackdrop,
                backdropScale = resolutionScale,
            )
        }
    }
}
