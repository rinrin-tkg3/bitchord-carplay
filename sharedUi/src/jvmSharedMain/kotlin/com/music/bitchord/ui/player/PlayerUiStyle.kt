package com.music.bitchord.ui.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.settings.AppUiStyle
import com.music.bitchord.data.settings.GlassHqMaterial
import com.music.bitchord.data.settings.GlassHqTint
import com.music.bitchord.data.settings.MaterialGlassGeometry
import com.music.bitchord.data.settings.MaterialGlassPalette
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.ic_player_next
import com.music.bitchord.sharedui.resources.ic_player_pause
import com.music.bitchord.sharedui.resources.ic_player_play
import com.music.bitchord.sharedui.resources.ic_player_previous
import com.music.bitchord.sharedui.resources.pause
import com.music.bitchord.sharedui.resources.play
import com.music.bitchord.sharedui.resources.widget_next
import com.music.bitchord.sharedui.resources.widget_previous
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

@Immutable
internal data class PlayerUiStyleState(
    val uiStyle: AppUiStyle,
    val isGlassHq: Boolean,
    val isMaterialGlass: Boolean,
    val glassHqClear: Boolean,
    val glassHqTint: Color,
    val glassHqInteractiveFlex: Boolean,
    val mgMorph: Boolean,
    val mgGooey: Boolean,
    val mgContainer: Color,
    val mgOnContainer: Color,
    val mgAccent: Color,
    val mgOnAccent: Color,
    val mgRim: Color,
)

@Composable
internal fun rememberPlayerUiStyleState(): PlayerUiStyleState {
    val uiStyle by PlayerSettings.uiStyle.collectAsStateWithLifecycle()
    val hqMat by PlayerSettings.glassHqMaterial.collectAsStateWithLifecycle()
    val hqTint by PlayerSettings.glassHqTint.collectAsStateWithLifecycle()
    val hqFlex by PlayerSettings.glassHqInteractiveFlex.collectAsStateWithLifecycle()
    val mgPalette by PlayerSettings.materialGlassPalette.collectAsStateWithLifecycle()
    val mgMorph by PlayerSettings.materialGlassMorph.collectAsStateWithLifecycle()
    val mgGooey by PlayerSettings.materialGlassGooey.collectAsStateWithLifecycle()

    val (targetContainer, targetOnContainer, targetAccent, targetOnAccent, targetRim) =
        remember(mgPalette) { playerMgColorsFor(mgPalette) }

    val mgContainer by animateColorAsState(targetContainer, tween(300), label = "playerMgContainer")
    val mgOnContainer by animateColorAsState(targetOnContainer, tween(300), label = "playerMgOnContainer")
    val mgAccent by animateColorAsState(targetAccent, tween(300), label = "playerMgAccent")
    val mgOnAccent by animateColorAsState(targetOnAccent, tween(300), label = "playerMgOnAccent")
    val mgRim by animateColorAsState(targetRim, tween(300), label = "playerMgRim")

    val tintColor = if (hqTint == GlassHqTint.NONE) Color.Transparent else Color(hqTint.argb.toInt())

    return PlayerUiStyleState(
        uiStyle = uiStyle,
        isGlassHq = uiStyle == AppUiStyle.GLASS_HQ,
        isMaterialGlass = uiStyle == AppUiStyle.MATERIAL_GLASS,
        glassHqClear = hqMat == GlassHqMaterial.CLEAR,
        glassHqTint = tintColor,
        glassHqInteractiveFlex = hqFlex,
        mgMorph = mgMorph,
        mgGooey = mgGooey,
        mgContainer = mgContainer,
        mgOnContainer = mgOnContainer,
        mgAccent = mgAccent,
        mgOnAccent = mgOnAccent,
        mgRim = mgRim,
    )
}

private data class PlayerMgColors(
    val container: Color,
    val onContainer: Color,
    val accent: Color,
    val onAccent: Color,
    val rim: Color,
)

private fun playerMgColorsFor(palette: MaterialGlassPalette): PlayerMgColors = when (palette) {
    MaterialGlassPalette.DYNAMIC_ARTWORK,
    MaterialGlassPalette.EXPRESSIVE_LAVENDER -> PlayerMgColors(
        container = Color(0xFF4F378B),
        onContainer = Color(0xFFEADDFF),
        accent = Color(0xFFD0BCFF),
        onAccent = Color(0xFF381E72),
        rim = Color(0xFFEADDFF),
    )
    MaterialGlassPalette.OCEAN_CYAN -> PlayerMgColors(
        container = Color(0xFF004F4F),
        onContainer = Color(0xFF9EF2F1),
        accent = Color(0xFF80D5D4),
        onAccent = Color(0xFF003737),
        rim = Color(0xFFA6F7F6),
    )
    MaterialGlassPalette.ROSE_QUARTZ -> PlayerMgColors(
        container = Color(0xFF7D2948),
        onContainer = Color(0xFFFFD9E2),
        accent = Color(0xFFFFB1C8),
        onAccent = Color(0xFF5E1132),
        rim = Color(0xFFFFDCE5),
    )
    MaterialGlassPalette.FOREST_MINT -> PlayerMgColors(
        container = Color(0xFF145234),
        onContainer = Color(0xFFADF4CA),
        accent = Color(0xFF91D7AF),
        onAccent = Color(0xFF00391F),
        rim = Color(0xFFBBF7D4),
    )
    MaterialGlassPalette.AMBER_GOLD -> PlayerMgColors(
        container = Color(0xFF633F00),
        onContainer = Color(0xFFFFDDB3),
        accent = Color(0xFFFBB954),
        onAccent = Color(0xFF452B00),
        rim = Color(0xFFFFE4BE),
    )
    MaterialGlassPalette.MONOCHROME -> PlayerMgColors(
        container = Color(0xFF3A3A3E),
        onContainer = Color(0xFFF4F4F6),
        accent = Color(0xFFE5E5EA),
        onAccent = Color(0xFF141416),
        rim = Color(0xFFFFFFFF),
    )
}

/** 2-lobe horizontal rim brush mimicking Glass-HQ's specular edge refraction over dark player backgrounds. */
internal fun Modifier.glassHqRim(shape: Shape, isClear: Boolean, tint: Color = Color.Transparent): Modifier {
    val topAlpha = if (isClear) 0.64f else 0.48f
    val midAlpha = if (isClear) 0.08f else 0.10f
    val botAlpha = if (isClear) 0.42f else 0.26f
    val fillAlpha = if (isClear) 0.12f else 0.26f
    val baseFill = if (tint != Color.Transparent) {
        tint.copy(alpha = if (isClear) 0.22f else 0.30f)
    } else {
        Color.White.copy(alpha = fillAlpha)
    }
    return background(baseFill, shape).border(
        width = if (isClear) 1.dp else 0.9.dp,
        brush = Brush.verticalGradient(
            0f to Color.White.copy(alpha = topAlpha),
            0.5f to Color.White.copy(alpha = midAlpha),
            1f to Color.White.copy(alpha = botAlpha),
        ),
        shape = shape,
    )
}

/** Material Glass rim (45-degree expressive glow over translucent container fill). */
internal fun Modifier.materialGlassRim(shape: Shape, rimColor: Color): Modifier =
    border(
        width = 1.dp,
        brush = Brush.linearGradient(
            0f to rimColor.copy(alpha = 0.56f),
            0.5f to rimColor.copy(alpha = 0.14f),
            1f to rimColor.copy(alpha = 0.34f),
        ),
        shape = shape,
    )

@Composable
internal fun rememberPlayerMorphShape(
    height: Dp,
    morphed: Boolean,
    enabled: Boolean,
    reduceMotion: Boolean,
): RoundedCornerShape {
    val rest = height / 2
    val target = if (enabled && morphed) MaterialGlassGeometry.pressCornerDp(height.value).dp else rest
    val corner by if (reduceMotion) {
        androidx.compose.runtime.rememberUpdatedState(target)
    } else {
        animateDpAsState(
            targetValue = target,
            animationSpec = spring(dampingRatio = 0.65f, stiffness = 480f),
            label = "playerMgCorner",
        )
    }
    return RoundedCornerShape(corner)
}

/**
 * Material Glass (M3 Expressive + Liquid Glass) transport row:
 * - State is shape + color: Play/Pause morphs between pill (paused) and rounded square (playing)
 *   in vibrant M3E accent, flanked by Prev / Next container glass buttons.
 * - Press uses 1.12x spring growth + corner morph + actor/reactor neighbor push.
 * - When [PlayerUiStyleState.mgGooey] is enabled on Android 12+, renders a live metaball bridge
 *   backdrop behind razor-sharp overlay glyphs.
 */
@Composable
internal fun MaterialGlassTransportRow(
    style: PlayerUiStyleState,
    isPlaying: Boolean,
    isLoading: Boolean,
    previousEnabled: Boolean,
    nextEnabled: Boolean,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    compact: Boolean,
    reduceAnimation: Boolean,
) {
    val haptics = rememberHaptics()
    val density = LocalDensity.current
    val prevSource = remember { MutableInteractionSource() }
    val playSource = remember { MutableInteractionSource() }
    val nextSource = remember { MutableInteractionSource() }

    val prevPressed by prevSource.collectIsPressedAsState()
    val playPressed by playSource.collectIsPressedAsState()
    val nextPressed by nextSource.collectIsPressedAsState()

    val travelMerge = remember { Animatable(0f) }
    LaunchedEffect(isPlaying, reduceAnimation) {
        if (!reduceAnimation && style.mgGooey) {
            travelMerge.snapTo(1f)
            travelMerge.animateTo(0f, tween(durationMillis = 420))
        }
    }

    val scaleSpec = spring<Float>(dampingRatio = 0.54f, stiffness = 440f)
    val prevPressFrac by animateFloatAsState(if (prevPressed) 1f else 0f, scaleSpec, label = "mgPrevP")
    val playPressFrac by animateFloatAsState(if (playPressed) 1f else 0f, scaleSpec, label = "mgPlayP")
    val nextPressFrac by animateFloatAsState(if (nextPressed) 1f else 0f, scaleSpec, label = "mgNextP")

    val prevScale = 1f + (MaterialGlassGeometry.PRESS_SCALE - 1f) * prevPressFrac
    val playScale = 1f + (MaterialGlassGeometry.PRESS_SCALE - 1f) * playPressFrac
    val nextScale = 1f + (MaterialGlassGeometry.PRESS_SCALE - 1f) * nextPressFrac

    // Actor/reactor nudge: pressing Play nudges side buttons gently inward/outward with spring resonance
    val nudgePx = with(density) { (4.dp * (playPressFrac - travelMerge.value * 0.45f)).toPx() }

    val sideWidth = if (compact) 58.dp else 72.dp
    val sideHeight = if (compact) 52.dp else 64.dp
    val playWidth = if (compact) 76.dp else 94.dp
    val playHeight = if (compact) 58.dp else 74.dp

    val prevShape = rememberPlayerMorphShape(sideHeight, prevPressed, style.mgMorph, reduceAnimation)
    val playShape = rememberPlayerMorphShape(playHeight, isPlaying || playPressed, style.mgMorph, reduceAnimation)
    val nextShape = rememberPlayerMorphShape(sideHeight, nextPressed, style.mgMorph, reduceAnimation)

    val playFill by animateColorAsState(
        if (isPlaying) style.mgAccent.copy(alpha = 0.88f) else style.mgContainer.copy(alpha = 0.72f),
        tween(240),
        label = "mgPlayFill",
    )
    val playGlyphTint by animateColorAsState(
        if (isPlaying) style.mgOnAccent else style.mgOnContainer,
        tween(240),
        label = "mgPlayInk",
    )
    val sideFill = style.mgContainer.copy(alpha = 0.64f)

    // Keep height >= 92dp in regular layout so vertical spacing around the transport never jumps
    val rowHeight = if (compact) 76.dp else 92.dp
    val gooeyActive = style.mgGooey && materialGlassGooeySupported() && !reduceAnimation

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(rowHeight),
        contentAlignment = Alignment.Center,
    ) {
        if (gooeyActive) {
            // Silhouette layer under Filter(Blur -> AlphaThreshold) for smooth liquid bridging
            val bridgeExpand = travelMerge.value * 0.14f + maxOf(prevPressFrac, playPressFrac, nextPressFrac) * 0.08f
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(rowHeight)
                    .materialGlassGooeyGroup(enabled = true, blurRadius = 11.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .offset { IntOffset((-nudgePx).roundToInt(), 0) }
                        .graphicsLayer {
                            scaleX = prevScale + bridgeExpand
                            scaleY = prevScale + bridgeExpand * 0.5f
                        }
                        .size(sideWidth, sideHeight)
                        .alpha(if (previousEnabled) 1f else 0.35f)
                        .background(sideFill, prevShape),
                )
                Box(
                    Modifier
                        .graphicsLayer {
                            scaleX = playScale + bridgeExpand
                            scaleY = playScale + bridgeExpand * 0.5f
                        }
                        .size(playWidth, playHeight)
                        .background(playFill, playShape),
                )
                Box(
                    Modifier
                        .offset { IntOffset(nudgePx.roundToInt(), 0) }
                        .graphicsLayer {
                            scaleX = nextScale + bridgeExpand
                            scaleY = nextScale + bridgeExpand * 0.5f
                        }
                        .size(sideWidth, sideHeight)
                        .alpha(if (nextEnabled) 1f else 0.35f)
                        .background(sideFill, nextShape),
                )
            }
        }

        // Foreground glassy surfaces (when gooey is off) + always crisp icons & specular rims
        Row(
            modifier = Modifier.fillMaxWidth().height(rowHeight),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MgTransportButton(
                icon = Res.drawable.ic_player_previous,
                contentDescription = stringResource(Res.string.widget_previous),
                width = sideWidth,
                height = sideHeight,
                iconSize = if (compact) 30.dp else 36.dp,
                shape = prevShape,
                fillColor = if (gooeyActive) sideFill.copy(alpha = 0.22f) else sideFill,
                rimColor = style.mgRim,
                iconTint = style.mgOnContainer,
                scale = prevScale,
                offsetX = { (-nudgePx).roundToInt() },
                enabled = previousEnabled,
                interactionSource = prevSource,
                onClick = {
                    haptics.play(Haptic.SkipPrevious)
                    onPrevious()
                },
            )
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        scaleX = playScale
                        scaleY = playScale
                    }
                    .size(playWidth, playHeight)
                    .clip(playShape)
                    .background(if (gooeyActive) playFill.copy(alpha = 0.28f) else playFill, playShape)
                    .materialGlassRim(playShape, style.mgRim)
                    .clickable(
                        interactionSource = playSource,
                        indication = null,
                        enabled = !isLoading,
                        role = Role.Button,
                    ) {
                        haptics.play(if (isPlaying) Haptic.Pause else Haptic.Resume)
                        onPlayPause()
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        color = playGlyphTint,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(if (compact) 28.dp else 34.dp),
                    )
                } else {
                    Icon(
                        painter = painterResource(if (isPlaying) Res.drawable.ic_player_pause else Res.drawable.ic_player_play),
                        contentDescription = stringResource(if (isPlaying) Res.string.pause else Res.string.play),
                        tint = playGlyphTint,
                        modifier = Modifier.size(if (compact) 34.dp else 44.dp),
                    )
                }
            }
            MgTransportButton(
                icon = Res.drawable.ic_player_next,
                contentDescription = stringResource(Res.string.widget_next),
                width = sideWidth,
                height = sideHeight,
                iconSize = if (compact) 30.dp else 36.dp,
                shape = nextShape,
                fillColor = if (gooeyActive) sideFill.copy(alpha = 0.22f) else sideFill,
                rimColor = style.mgRim,
                iconTint = style.mgOnContainer,
                scale = nextScale,
                offsetX = { nudgePx.roundToInt() },
                enabled = nextEnabled,
                interactionSource = nextSource,
                onClick = {
                    haptics.play(Haptic.SkipNext)
                    onNext()
                },
            )
        }
    }
}

@Composable
private fun MgTransportButton(
    icon: DrawableResource,
    contentDescription: String,
    width: Dp,
    height: Dp,
    iconSize: Dp,
    shape: Shape,
    fillColor: Color,
    rimColor: Color,
    iconTint: Color,
    scale: Float,
    offsetX: () -> Int,
    enabled: Boolean,
    interactionSource: MutableInteractionSource,
    onClick: () -> Unit,
) {
    val alpha by animateFloatAsState(if (enabled) 1f else 0.34f, label = "mgBtnAlpha")
    Box(
        modifier = Modifier
            .offset { IntOffset(offsetX(), 0) }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
            }
            .size(width, height)
            .clip(shape)
            .background(fillColor, shape)
            .materialGlassRim(shape, rimColor)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = contentDescription,
            tint = iconTint,
            modifier = Modifier.size(iconSize),
        )
    }
}
