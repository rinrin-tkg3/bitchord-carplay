package com.music.bitchord.ui.components

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect as PlatformRenderEffect
import android.graphics.Shader as PlatformShader
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.settings.AppSettings
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import com.music.bitchord.data.settings.AppUiStyle
import com.music.bitchord.data.settings.GlassHqMaterial
import com.music.bitchord.data.settings.GlassHqTint
import com.music.bitchord.data.settings.MaterialGlassGeometry
import com.music.bitchord.data.settings.MaterialGlassPalette
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.launch
import org.intellij.lang.annotations.Language

val LocalAppUiStyle = compositionLocalOf { AppUiStyle.CLASSIC_FROST }
val LocalGlassHqMaterial = compositionLocalOf { GlassHqMaterial.REGULAR }
val LocalGlassHqTint = compositionLocalOf { GlassHqTint.NONE }
val LocalGlassHqInteractiveFlex = compositionLocalOf { true }
val LocalMaterialGlassPalette = compositionLocalOf { MaterialGlassPalette.DYNAMIC_ARTWORK }
val LocalMaterialGlassMorph = compositionLocalOf { true }
val LocalMaterialGlassGooey = compositionLocalOf { true }

/** Collects and provides all UI style settings so MainActivity stays compact. */
@Composable
fun ProvideUiStyleLocals(content: @Composable () -> Unit) {
    val uiStyle by AppSettings.uiStyle.collectAsStateWithLifecycle()
    val glassHqMaterial by AppSettings.glassHqMaterial.collectAsStateWithLifecycle()
    val glassHqTint by AppSettings.glassHqTint.collectAsStateWithLifecycle()
    val glassHqInteractiveFlex by AppSettings.glassHqInteractiveFlex.collectAsStateWithLifecycle()
    val materialGlassPalette by AppSettings.materialGlassPalette.collectAsStateWithLifecycle()
    val materialGlassMorph by AppSettings.materialGlassMorph.collectAsStateWithLifecycle()
    val materialGlassGooey by AppSettings.materialGlassGooey.collectAsStateWithLifecycle()

    CompositionLocalProvider(
        LocalAppUiStyle provides uiStyle,
        LocalGlassHqMaterial provides glassHqMaterial,
        LocalGlassHqTint provides glassHqTint,
        LocalGlassHqInteractiveFlex provides glassHqInteractiveFlex,
        LocalMaterialGlassPalette provides materialGlassPalette,
        LocalMaterialGlassMorph provides materialGlassMorph,
        LocalMaterialGlassGooey provides materialGlassGooey,
        content = content,
    )
}

/**
 * M3 Expressive + Material Glass color tokens, mirroring Rahkeen/MaterialGlass's
 * one-family role model: resting container / on-container + active accent / on-accent.
 */
@Immutable
data class MaterialGlassColors(
    val containerColor: Color,
    val onContainerColor: Color,
    val accentColor: Color,
    val onAccentColor: Color,
    val rimColor: Color,
)

@Composable
fun rememberMaterialGlassColors(
    palette: MaterialGlassPalette = LocalMaterialGlassPalette.current,
    darkTheme: Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.5f,
): MaterialGlassColors {
    val target = remember(palette, darkTheme) { materialGlassColorsFor(palette, darkTheme) }
    val container by animateColorAsState(target.containerColor, tween(320), label = "mgContainer")
    val onContainer by animateColorAsState(target.onContainerColor, tween(320), label = "mgOnContainer")
    val accent by animateColorAsState(target.accentColor, tween(320), label = "mgAccent")
    val onAccent by animateColorAsState(target.onAccentColor, tween(320), label = "mgOnAccent")
    val rim by animateColorAsState(target.rimColor, tween(320), label = "mgRim")
    return MaterialGlassColors(
        containerColor = container,
        onContainerColor = onContainer,
        accentColor = accent,
        onAccentColor = onAccent,
        rimColor = rim,
    )
}

internal fun materialGlassColorsFor(
    palette: MaterialGlassPalette,
    darkTheme: Boolean,
): MaterialGlassColors = when (palette) {
    MaterialGlassPalette.DYNAMIC_ARTWORK,
    MaterialGlassPalette.EXPRESSIVE_LAVENDER -> if (darkTheme) {
        MaterialGlassColors(
            containerColor = Color(0xFF4F378B),
            onContainerColor = Color(0xFFEADDFF),
            accentColor = Color(0xFFD0BCFF),
            onAccentColor = Color(0xFF381E72),
            rimColor = Color(0xFFEADDFF),
        )
    } else {
        MaterialGlassColors(
            containerColor = Color(0xFFEADDFF),
            onContainerColor = Color(0xFF21005D),
            accentColor = Color(0xFF6750A4),
            onAccentColor = Color.White,
            rimColor = Color(0xFF6750A4),
        )
    }

    MaterialGlassPalette.OCEAN_CYAN -> if (darkTheme) {
        MaterialGlassColors(
            containerColor = Color(0xFF004F4F),
            onContainerColor = Color(0xFF9EF2F1),
            accentColor = Color(0xFF80D5D4),
            onAccentColor = Color(0xFF003737),
            rimColor = Color(0xFFA6F7F6),
        )
    } else {
        MaterialGlassColors(
            containerColor = Color(0xFFC2F0EF),
            onContainerColor = Color(0xFF002020),
            accentColor = Color(0xFF006A6A),
            onAccentColor = Color.White,
            rimColor = Color(0xFF006A6A),
        )
    }

    MaterialGlassPalette.ROSE_QUARTZ -> if (darkTheme) {
        MaterialGlassColors(
            containerColor = Color(0xFF7D2948),
            onContainerColor = Color(0xFFFFD9E2),
            accentColor = Color(0xFFFFB1C8),
            onAccentColor = Color(0xFF5E1132),
            rimColor = Color(0xFFFFDCE5),
        )
    } else {
        MaterialGlassColors(
            containerColor = Color(0xFFFFD9E2),
            onContainerColor = Color(0xFF3E001D),
            accentColor = Color(0xFF984061),
            onAccentColor = Color.White,
            rimColor = Color(0xFF984061),
        )
    }

    MaterialGlassPalette.FOREST_MINT -> if (darkTheme) {
        MaterialGlassColors(
            containerColor = Color(0xFF145234),
            onContainerColor = Color(0xFFADF4CA),
            accentColor = Color(0xFF91D7AF),
            onAccentColor = Color(0xFF00391F),
            rimColor = Color(0xFFBBF7D4),
        )
    } else {
        MaterialGlassColors(
            containerColor = Color(0xFFC5F7DA),
            onContainerColor = Color(0xFF002110),
            accentColor = Color(0xFF2B6B46),
            onAccentColor = Color.White,
            rimColor = Color(0xFF2B6B46),
        )
    }

    MaterialGlassPalette.AMBER_GOLD -> if (darkTheme) {
        MaterialGlassColors(
            containerColor = Color(0xFF633F00),
            onContainerColor = Color(0xFFFFDDB3),
            accentColor = Color(0xFFFBB954),
            onAccentColor = Color(0xFF452B00),
            rimColor = Color(0xFFFFE4BE),
        )
    } else {
        MaterialGlassColors(
            containerColor = Color(0xFFFFE2B8),
            onContainerColor = Color(0xFF291800),
            accentColor = Color(0xFF825500),
            onAccentColor = Color.White,
            rimColor = Color(0xFF825500),
        )
    }

    MaterialGlassPalette.MONOCHROME -> if (darkTheme) {
        MaterialGlassColors(
            containerColor = Color(0xFF3A3A3E),
            onContainerColor = Color(0xFFF4F4F6),
            accentColor = Color(0xFFE5E5EA),
            onAccentColor = Color(0xFF141416),
            rimColor = Color.White,
        )
    } else {
        MaterialGlassColors(
            containerColor = Color(0xFFEAEAEF),
            onContainerColor = Color(0xFF161618),
            accentColor = Color(0xFF2C2C30),
            onAccentColor = Color.White,
            rimColor = Color(0xFF3A3A3E),
        )
    }
}

/**
 * Interactive Flex gesture state for [AppUiStyle.GLASS_HQ]: tracks pointer
 * location, spring-damped press intensity, and subtle finger-follow lean.
 */
@Stable
class GlassHqFlexState {
    var pressed by mutableStateOf(false)
        internal set
    var pointerPosPx by mutableStateOf<Offset?>(null)
        internal set
    var leanOffsetPx by mutableStateOf(Offset.Zero)
        internal set
    var pressProgress by mutableFloatStateOf(0f)
        internal set
}

@Composable
fun rememberGlassHqFlexState(enabled: Boolean = true): GlassHqFlexState {
    val state = remember { GlassHqFlexState() }
    val targetPress = if (enabled && state.pressed) 1f else 0f
    val animPress by animateFloatAsState(
        targetValue = targetPress,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = 380f),
        label = "glassHqPress",
    )
    state.pressProgress = animPress
    return state
}

/**
 * Attaches non-consuming pointer tracking so [AppUiStyle.GLASS_HQ] surfaces
 * respond with subtle iOS 26 elastic scale, directional lean, and specular highlight.
 */
@Composable
fun Modifier.glassHqFlex(
    state: GlassHqFlexState,
    enabled: Boolean = LocalGlassHqInteractiveFlex.current && LocalAppUiStyle.current == AppUiStyle.GLASS_HQ,
    maxLeanDp: Dp = 4.dp,
): Modifier {
    if (!enabled) return this
    val scope = rememberCoroutineScope()
    val maxLeanPx = with(LocalDensity.current) { maxLeanDp.toPx() }
    val leanX = remember { Animatable(0f) }
    val leanY = remember { Animatable(0f) }

    val activeScale = 1f + 0.042f * state.pressProgress
    return this
        .pointerInput(state, maxLeanPx) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                state.pressed = true
                state.pointerPosPx = down.position
                val startPos = down.position
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null || !change.pressed) {
                        state.pressed = false
                        scope.launch {
                            launch { leanX.animateTo(0f, spring(dampingRatio = 0.58f, stiffness = 340f)) }
                            launch { leanY.animateTo(0f, spring(dampingRatio = 0.58f, stiffness = 340f)) }
                        }
                        break
                    }
                    state.pointerPosPx = change.position
                    val delta = change.position - startPos
                    val targetX = (delta.x * 0.16f).coerceIn(-maxLeanPx, maxLeanPx)
                    val targetY = (delta.y * 0.16f).coerceIn(-maxLeanPx, maxLeanPx)
                    scope.launch {
                        leanX.snapTo(targetX)
                        leanY.snapTo(targetY)
                    }
                }
            }
        }
        .graphicsLayer {
            translationX = leanX.value
            translationY = leanY.value
            scaleX = activeScale
            scaleY = activeScale
        }
}

/**
 * Rahkeen's `PressSpring` physics with minimum 75% press completion threshold
 * so quick taps still play the full M3 Expressive squish & rebound.
 */
@Composable
fun rememberMaterialGlassPressProgress(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
): Float {
    val anim = remember { Animatable(0f, visibilityThreshold = 0.001f) }
    val pressed by interactionSource.collectIsPressedAsState()
    LaunchedEffect(interactionSource, enabled) {
        if (!enabled) {
            anim.snapTo(0f)
            return@LaunchedEffect
        }
        interactionSource.interactions
            .scan(emptySet<PressInteraction.Press>()) { active, interaction ->
                when (interaction) {
                    is PressInteraction.Press -> active + interaction
                    is PressInteraction.Release -> active - interaction.press
                    is PressInteraction.Cancel -> active - interaction.press
                    else -> active
                }
            }
            .map { it.isNotEmpty() }
            .distinctUntilChanged()
            .collect { isDown ->
                if (isDown) {
                    anim.animateTo(
                        1f,
                        spring(dampingRatio = 0.62f, stiffness = 460f, visibilityThreshold = 0.001f),
                    )
                } else {
                    snapshotFlow { anim.value }.first { it >= MaterialGlassGeometry.PRESS_RELEASE_THRESHOLD || !pressed }
                    anim.animateTo(
                        0f,
                        spring(dampingRatio = 0.56f, stiffness = 360f, visibilityThreshold = 0.001f),
                    )
                }
            }
    }
    return anim.value
}

/** Computes a morphed [RoundedCornerShape] between pill/circle rest corner and M3E [PressShape] corner. */
@Composable
fun rememberMaterialGlassShape(
    heightDp: Dp,
    active: Boolean,
    pressedProgress: Float,
    enabled: Boolean = LocalMaterialGlassMorph.current,
    restCornerDp: Dp = heightDp / 2,
): RoundedCornerShape {
    val morphedCornerTarget = MaterialGlassGeometry.pressCornerDp(heightDp.value).dp
    val morphFraction = if (!enabled) 0f else maxOf(if (active) 1f else 0f, pressedProgress.coerceIn(0f, 1f))
    val cornerDp by animateDpAsState(
        targetValue = lerp(restCornerDp, morphedCornerTarget, morphFraction),
        animationSpec = spring(dampingRatio = 0.68f, stiffness = 500f),
        label = "mgShapeCorner",
    )
    return RoundedCornerShape(cornerDp)
}

/**
 * Gooey metaball RenderEffect for API 31+ (`Blur` + Alpha Threshold `ColorMatrix`).
 * Intended to be applied to a background silhouette layer whose children contain
 * solid/tinted pill shapes so nearby shapes melt smoothly together while crisp
 * foreground icons render unblurred in a sibling overlay layer.
 */
@Composable
fun Modifier.materialGlassGooeyLayer(
    enabled: Boolean,
    blurRadius: Dp = 12.dp,
): Modifier {
    if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return this
    val blurPx = with(LocalDensity.current) { blurRadius.toPx().coerceIn(2f, 36f) }
    val effect = remember(blurPx) {
        val alphaThreshold = ColorMatrix(
            floatArrayOf(
                1f, 0f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f, 0f,
                0f, 0f, 1f, 0f, 0f,
                0f, 0f, 0f, 22f, -10.5f * 255f,
            ),
        )
        PlatformRenderEffect.createChainEffect(
            PlatformRenderEffect.createColorFilterEffect(ColorMatrixColorFilter(alphaThreshold)),
            PlatformRenderEffect.createBlurEffect(blurPx, blurPx, PlatformShader.TileMode.CLAMP),
        ).asComposeRenderEffect()
    }
    return graphicsLayer {
        renderEffect = effect
    }
}

/**
 * AGSL single-surface smooth-union SDF + bevel refraction shader adapted directly from
 * Rahkeen/MaterialGlass (`GlassShader.kt`), supporting up to 4 grouped controls in one pass.
 */
@Language("AGSL")
internal val MaterialGlassGroupShaderString = """
    uniform shader background;
    uniform int count;
    uniform float2 centers[4];
    uniform float2 halfSizes[4];
    uniform float4 cornerRadii[4];
    uniform float4 tints[4];
    uniform float mergeRadii[4];
    uniform float extrusion;
    uniform float bevelWidth;
    uniform float strength;
    uniform float aberration;

    const float eps = 2.0;

    float sdRoundedRectMG(float2 p, float2 halfSize, float4 radii) {
        float2 side = p.x > 0.0 ? radii.yz : radii.xw;
        float cornerRadius = p.y > 0.0 ? side.y : side.x;
        cornerRadius = clamp(cornerRadius, 0.0, min(halfSize.x, halfSize.y));
        float2 q = abs(p) - halfSize + cornerRadius;
        return -(length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - cornerRadius);
    }

    float smoothUnionMG(float a, float b, float k) {
        if (k <= 0.0) return max(a, b);
        float h = clamp(0.5 + 0.5 * (a - b) / k, 0.0, 1.0);
        return mix(b, a, h) + k * h * (1.0 - h);
    }

    float sceneSDFMG(float2 point, out float4 tint) {
        float d = -1.0e5;
        float nearest = -1.0e5;
        float nearestMerge = 0.0;
        tint = float4(0.0);
        for (int i = 0; i < 4; i++) {
            if (i >= count) break;
            float di = sdRoundedRectMG(point - centers[i], halfSizes[i], cornerRadii[i]);
            float merge = mergeRadii[i];
            float k = max(merge, nearestMerge);
            float h = k <= 0.0
                ? (d > di ? 1.0 : 0.0)
                : clamp(0.5 + 0.5 * (d - di) / k, 0.0, 1.0);
            tint = mix(tints[i], tint, h);
            d = smoothUnionMG(d, di, k);
            if (di > nearest) {
                nearest = di;
                nearestMerge = merge;
            }
        }
        return d;
    }

    float sceneHeightMG(float2 point) {
        float4 unused;
        float d = sceneSDFMG(point, unused);
        float t = clamp(d / max(bevelWidth, 1.0), 0.0, 1.0);
        return extrusion * sqrt(max(1.0 - (1.0 - t) * (1.0 - t), 0.0));
    }

    half4 main(float2 point) {
        float4 tint;
        float d = sceneSDFMG(point, tint);
        float mask = smoothstep(-1.0, 1.0, d);
        if (mask <= 0.0) return half4(0.0);

        if (d > bevelWidth + eps) {
            half3 seen = background.eval(point).rgb;
            return half4(mix(seen, half3(tint.rgb), clamp(tint.a, 0.0, 0.9)), mask);
        }

        float hL = sceneHeightMG(point - float2(eps, 0.0));
        float hR = sceneHeightMG(point + float2(eps, 0.0));
        float hD = sceneHeightMG(point - float2(0.0, eps));
        float hU = sceneHeightMG(point + float2(0.0, eps));
        float3 n = normalize(float3(hL - hR, hD - hU, 2.0 * eps));

        float3 viewDir = float3(0.0, 0.0, 1.0);
        float3 refracted = refract(viewDir, n, 1.0 / 1.5);
        float2 offset = refracted.xy * strength;
        float2 abOffset = refracted.xy * aberration;
        half r = background.eval(point + offset + abOffset).r;
        half g = background.eval(point + offset).g;
        half b = background.eval(point + offset - abOffset).b;
        half3 tinted = mix(half3(r, g, b), half3(tint.rgb), clamp(tint.a, 0.0, 0.9));

        float fresnel = 1.0 - dot(n, viewDir);
        float2 lightDir = float2(0.7071, 0.7071);
        float2 rimDir = normalize(n.xy + float2(1e-5, 0.0));
        float directional = pow(abs(dot(rimDir, lightDir)), 4.0);
        float rim = fresnel * (0.15 + 0.85 * directional);
        half3 lit = clamp(tinted + half3(rim), 0.0, 1.0);
        return mix(half4(0.0), half4(lit, 1.0), mask);
    }
""".trimIndent()
