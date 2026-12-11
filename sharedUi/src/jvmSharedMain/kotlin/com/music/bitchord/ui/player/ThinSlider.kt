package com.music.bitchord.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.data.settings.MixBlend
import com.music.bitchord.data.settings.SeekBarStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Apple Music's scrubber: a hairline capsule with no thumb knob, which
 * thickens under your finger and settles back when you let go. Material's
 * Slider can't be shaped like this — it always draws a thumb and a tall
 * track — so this is drawn directly.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ThinSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onValueChangeFinished: (() -> Unit)? = null,
    /**
     * Sends the same travelling sheen across the bar while a version swap is crossfading.
     * Kept separate from [loading]: a mix is playback feedback, not a wait state. An Automix
     * blend draws [mixPulse] instead and suppresses this.
     */
    mixing: Boolean = false,
    /**
     * The Automix blend's beat pulse — see [rememberMixPulse]. While a blend runs the fill
     * covers the whole bar, through both the outgoing and the incoming song, and breathes with
     * the blend's beat. Shared with whatever else pulses alongside the bar, so they stay in step.
     */
    mixPulse: MixPulse? = null,
    /**
     * Sends a travelling sheen across the whole bar — played *and* unplayed,
     * the bar's full thickness — for as long as it is true.
     *
     * The wait a version switch spends fetching and measuring the other cut is
     * a wait with no measurable fraction to draw, and a stock indeterminate
     * line sat on the scrubber like a second, uglier bar beside the one the
     * listener is already watching. The sheen claims the bar itself instead:
     * no extra chrome, no slot of its own, nothing shifting under it on the
     * frame the eye lands — just motion along the bar, pointing the way the
     * music is going.
     */
    loading: Boolean = false,
    /**
     * Span of the track, as fractions of its duration, that the next Automix
     * transition is planned to occupy. Drawn as a brighter stretch of the
     * unplayed bar so the mix is visible before it arrives.
     */
    transitionWindow: ClosedFloatingPointRange<Float>? = null,
    idleHeight: Dp = 7.dp,
    activeHeight: Dp = 12.dp,
    activeColor: Color = Color.White.copy(alpha = 0.92f),
    inactiveColor: Color = Color.White.copy(alpha = 0.26f),
    /** Halfway between the two track colours: visible against unplayed, invisible under played. */
    markerColor: Color = Color.White.copy(alpha = 0.5f),
    /**
     * Colour-dodges the bar into what is behind it, as the player's glyphs
     * are — see [vibrantChrome]. The colours are then the dodge's ink.
     */
    vibrant: Boolean = false,
    /** Visual design style for playback seek bars; volume sliders stay [SeekBarStyle.CAPSULE]. */
    style: SeekBarStyle = SeekBarStyle.CAPSULE,
    /** Drives live wave animation for wavy styles and spark glow for [SeekBarStyle.GLOW]. */
    isPlaying: Boolean = true,
    /** Disables continuous wave motion when reduced motion is enabled. */
    reduceAnimation: Boolean = false,
    /** Track duration in ms; when positive, shows a floating timestamp pill while scrubbing. */
    durationMs: Long = 0L,
) {
    var dragging by remember { mutableStateOf(false) }
    var lastDragFraction by remember { mutableFloatStateOf(value.coerceIn(0f, 1f)) }
    var sliderWidthPx by remember { mutableIntStateOf(0) }
    val height by animateDpAsState(
        targetValue = if (dragging) activeHeight else idleHeight,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "sliderHeight",
    )
    val dragProgress by animateFloatAsState(
        targetValue = if (dragging) 1f else 0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "sliderDragProgress",
    )
    val multiWaveAmplitudeFactor by animateFloatAsState(
        targetValue = if (style == SeekBarStyle.MULTI_WAVE && isPlaying) 1f else 0f,
        animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
        label = "multiWaveAmp",
    )
    // Persistent continuous phase accumulators for MULTI_WAVE: never snap back
    // to 0 on pause/resume, smoothly decelerate while flattening, and stop the
    // frame loop completely once flat (0 idle CPU while paused).
    var multiWavePhase1 by remember { mutableFloatStateOf(0f) }
    var multiWavePhase2 by remember { mutableFloatStateOf(0f) }
    val latestMultiWaveAmp = rememberUpdatedState(multiWaveAmplitudeFactor)
    val multiWaveLoopActive = style == SeekBarStyle.MULTI_WAVE &&
        !reduceAnimation &&
        (isPlaying || multiWaveAmplitudeFactor > 0.001f)
    LaunchedEffect(multiWaveLoopActive) {
        if (!multiWaveLoopActive) return@LaunchedEffect
        var lastNanos = System.nanoTime()
        val omega1 = (2.0 * PI / 2.6).toFloat()
        val omega2 = (2.0 * PI / 3.7).toFloat()
        while (true) {
            withFrameNanos {
                val now = System.nanoTime()
                val dtSec = ((now - lastNanos).coerceIn(0L, MAX_FRAME_NANOS) / 1_000_000_000.0).toFloat()
                lastNanos = now
                val amp = latestMultiWaveAmp.value
                multiWavePhase1 = SeekBarGeometry.advanceContinuousWavePhase(multiWavePhase1, dtSec, omega1, amp)
                multiWavePhase2 = SeekBarGeometry.advanceContinuousWavePhase(multiWavePhase2, dtSec, omega2, amp)
            }
        }
    }
    // Material 3 LinearWavyProgressIndicator snaps its internal waveOffset to 0
    // the moment waveSpeed transitions to 0.dp. Keep waveSpeed active across the
    // 500ms amplitude-flattening animation on pause so the wave flattens smoothly
    // in place with zero sideways jump, then turn waveSpeed off once flat.
    var wavyMotionActive by remember { mutableStateOf(isPlaying) }
    LaunchedEffect(style, isPlaying, reduceAnimation) {
        if (style != SeekBarStyle.WAVY || reduceAnimation) {
            wavyMotionActive = false
        } else if (isPlaying) {
            wavyMotionActive = true
        } else {
            delay(WAVY_PAUSE_SETTLE_GRACE_MS)
            wavyMotionActive = false
        }
    }
    // The sheen gets a minimum beat even when the switch resolves instantly —
    // a cached offset can land in a few hundred milliseconds — so its entry,
    // its sweep and its hand-over to the progress bar always play out as one
    // continuous morph, whenever the wait happened to start and stop. A flip
    // back to loading during the hold cancels it and the sheen simply stays,
    // so rapid toggling never blinks the bar out mid-morph.
    var shownLoading by remember { mutableStateOf(loading) }
    var sheenStart by remember { mutableStateOf(System.nanoTime()) }
    LaunchedEffect(loading) {
        if (loading) {
            sheenStart = System.nanoTime()
            shownLoading = true
        } else {
            val remaining = LOADING_MIN_MS - (System.nanoTime() - sheenStart) / 1_000_000L
            if (remaining > 0) delay(remaining)
            shownLoading = false
        }
    }
    // Both operations let the sheen claim the bar. A version switch is latched for a minimum
    // beat; a version swap's crossfade follows the audio engine and fades when it finishes.
    // An Automix blend has its own treatment — the beat pulse — and keeps the fill.
    val sheenVisible = shownLoading || (mixing && mixPulse?.active != true)
    // The window fades in when it is first known and out when it goes, and
    // the last one is kept drawn for the fade-out rather than vanishing.
    var shownWindow by remember { mutableStateOf(transitionWindow) }
    LaunchedEffect(transitionWindow) {
        if (transitionWindow != null) shownWindow = transitionWindow
    }
    val windowAlpha by animateFloatAsState(
        targetValue = if (transitionWindow != null) 1f else 0f,
        animationSpec = tween(durationMillis = WINDOW_FADE_MS, easing = FastOutSlowInEasing),
        label = "transitionWindowAlpha",
    )
    val fillFactor by animateFloatAsState(
        targetValue = if (sheenVisible) 0f else 1f,
        animationSpec = tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing),
        label = "fillFactor",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { sliderWidthPx = it.width }
            // Generous invisible touch target — the visible bar is only ~7dp.
            .height(activeHeight + 22.dp)
            // One gesture loop for both taps and drags. Two separate detectors
            // — a drag one plus a tap one — meant taps never landed: the drag
            // detector took the pointer and a tap has no drag to report.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    dragging = true
                    val startFrac = (down.position.x / size.width).coerceIn(0f, 1f)
                    lastDragFraction = startFrac
                    onValueChange(startFrac)

                    while (true) {
                        val event = awaitPointerEvent()
                        val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!pointer.pressed) {
                            pointer.consume()
                            break
                        }
                        if (pointer.positionChanged()) {
                            val nextFrac = (pointer.position.x / size.width).coerceIn(0f, 1f)
                            lastDragFraction = nextFrac
                            onValueChange(nextFrac)
                            pointer.consume()
                        }
                    }

                    dragging = false
                    onValueChangeFinished?.invoke()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (style == SeekBarStyle.WAVY) {
            val density = LocalDensity.current
            val cover = if (dragging) 0f else mixPulse?.cover ?: 0f
            val base = value.coerceIn(0f, 1f)
            val fraction = base + (1f - base) * cover
            val fillAlpha = if (dragging) activeColor.alpha else mixPulse?.alpha(activeColor.alpha) ?: activeColor.alpha
            val effectiveActive = activeColor.copy(alpha = fillAlpha)
            val strokePx = with(density) { (4.0f + 1.4f * dragProgress).dp.toPx() }
            val thumbWPx = with(density) { (4.6f + 1.4f * dragProgress).dp.toPx() }
            val indicatorStroke = remember(strokePx) {
                Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
            }
            val effectiveFraction = (fraction * fillFactor).coerceIn(0f, 1f)
            val alignedIndicatorProgress = SeekBarGeometry.wavyIndicatorProgress(
                fraction = effectiveFraction,
                widthPx = sliderWidthPx.toFloat(),
                strokeWidthPx = strokePx,
                thumbWidthPx = thumbWPx,
            )
            val latestIndicatorProgress = rememberUpdatedState(alignedIndicatorProgress)
            val progressProvider = remember { { latestIndicatorProgress.value } }
            val wavyAmplitudeProvider = remember(isPlaying) {
                { p: Float ->
                    if (isPlaying && p > 0.005f && p < 0.995f) 1f else 0f
                }
            }
            val wavyBoxHeight = activeHeight + 12.dp
            // Offscreen inner layer lets BlendMode.Clear carve a crisp pill mask
            // so semi-transparent wave/track ink never protrudes or double-blends
            // behind the vertical handle, while vibrantChrome blends the unified
            // result onto the artwork outside.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(wavyBoxHeight)
                    .vibrantChrome(vibrant)
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
                contentAlignment = Alignment.Center,
            ) {
                LinearWavyProgressIndicator(
                    progress = progressProvider,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(12.5.dp + (dragProgress * 3.0f).dp),
                    color = effectiveActive,
                    trackColor = inactiveColor,
                    stroke = indicatorStroke,
                    trackStroke = indicatorStroke,
                    gapSize = 0.dp,
                    stopSize = 4.dp,
                    amplitude = wavyAmplitudeProvider,
                    wavelength = 32.dp,
                    waveSpeed = if (wavyMotionActive && !reduceAnimation) 18.dp else 0.dp,
                )
                // Overlay Automix transition window + flush Material 3 vertical pill handle.
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(wavyBoxHeight),
                ) {
                    val centerY = size.height / 2f
                    drawTransitionWindowOverlay(
                        window = shownWindow,
                        windowAlpha = windowAlpha,
                        markerColor = markerColor,
                        top = centerY - strokePx / 2f,
                        trackHeight = strokePx,
                        radius = CornerRadius(strokePx / 2f),
                    )
                    if (fillFactor > 0.05f) {
                        val thumbH = (18.0f + 4.5f * dragProgress).dp.toPx().coerceAtMost(size.height)
                        val thumbX = SeekBarGeometry.thumbCenterX(
                            fraction = effectiveFraction,
                            widthPx = size.width,
                            thumbWidthPx = thumbWPx,
                        )
                        // Clear exact pill silhouette first so wave/track caps never
                        // show a double-alpha seam underneath a translucent handle.
                        drawRoundRect(
                            color = Color.Transparent,
                            topLeft = Offset(thumbX - thumbWPx / 2f, centerY - thumbH / 2f),
                            size = Size(thumbWPx, thumbH),
                            cornerRadius = CornerRadius(thumbWPx / 2f),
                            blendMode = BlendMode.Clear,
                        )
                        drawRoundRect(
                            color = effectiveActive.copy(alpha = (effectiveActive.alpha * fillFactor).coerceIn(0f, 1f)),
                            topLeft = Offset(thumbX - thumbWPx / 2f, centerY - thumbH / 2f),
                            size = Size(thumbWPx, thumbH),
                            cornerRadius = CornerRadius(thumbWPx / 2f),
                        )
                    }
                }
            }
        } else {
            val canvasHeight = when (style) {
                SeekBarStyle.CAPSULE -> height
                SeekBarStyle.MULTI_WAVE -> activeHeight + 14.dp
                else -> activeHeight + 10.dp
            }
            val needsOffscreen = style == SeekBarStyle.DASHED
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(canvasHeight)
                    .vibrantChrome(vibrant)
                    .then(
                        if (needsOffscreen) {
                            Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                val cover = if (dragging) 0f else mixPulse?.cover ?: 0f
                val base = value.coerceIn(0f, 1f)
                val fraction = base + (1f - base) * cover
                val fillAlpha = if (dragging) activeColor.alpha else mixPulse?.alpha(activeColor.alpha) ?: activeColor.alpha
                val effectiveActive = activeColor.copy(alpha = fillAlpha)

                when (style) {
                    SeekBarStyle.CAPSULE -> {
                        val radius = CornerRadius(size.height / 2f)
                        drawRoundRect(color = inactiveColor, cornerRadius = radius)
                        drawTransitionWindowOverlay(
                            window = shownWindow,
                            windowAlpha = windowAlpha,
                            markerColor = markerColor,
                            top = 0f,
                            trackHeight = size.height,
                            radius = radius,
                        )
                        val filled = size.width * fraction * fillFactor
                        if (filled > 0f) {
                            drawRoundRect(
                                color = effectiveActive,
                                size = Size(
                                    filled.coerceAtLeast(size.height * fillFactor).coerceAtMost(size.width),
                                    size.height,
                                ),
                                cornerRadius = radius,
                            )
                        }
                    }
                    SeekBarStyle.WAVY -> Unit
                    SeekBarStyle.MULTI_WAVE -> drawMultiWaveSeekBar(
                        fraction = fraction,
                        fillFactor = fillFactor,
                        dragProgress = dragProgress,
                        waveAmpFactor = multiWaveAmplitudeFactor,
                        phase1 = multiWavePhase1,
                        phase2 = multiWavePhase2,
                        activeColor = effectiveActive,
                        inactiveColor = inactiveColor,
                        shownWindow = shownWindow,
                        windowAlpha = windowAlpha,
                        markerColor = markerColor,
                    )
                    SeekBarStyle.DASHED -> drawDashedCapsuleSeekBar(
                        fraction = fraction,
                        fillFactor = fillFactor,
                        dragProgress = dragProgress,
                        activeColor = effectiveActive,
                        inactiveColor = inactiveColor,
                        shownWindow = shownWindow,
                        windowAlpha = windowAlpha,
                        markerColor = markerColor,
                    )
                    SeekBarStyle.DOTTED_ARROW -> drawDottedArrowSeekBar(
                        fraction = fraction,
                        fillFactor = fillFactor,
                        dragProgress = dragProgress,
                        activeColor = effectiveActive,
                        inactiveColor = inactiveColor,
                        shownWindow = shownWindow,
                        windowAlpha = windowAlpha,
                        markerColor = markerColor,
                    )
                    SeekBarStyle.WAVEFORM -> drawWaveformSeekBar(
                        fraction = fraction,
                        fillFactor = fillFactor,
                        dragProgress = dragProgress,
                        activeColor = effectiveActive,
                        inactiveColor = inactiveColor,
                        markerColor = markerColor,
                        shownWindow = shownWindow,
                        windowAlpha = windowAlpha,
                    )
                    SeekBarStyle.DOT -> drawDotSeekBar(
                        fraction = fraction,
                        fillFactor = fillFactor,
                        dragProgress = dragProgress,
                        activeColor = effectiveActive,
                        inactiveColor = inactiveColor,
                        shownWindow = shownWindow,
                        windowAlpha = windowAlpha,
                        markerColor = markerColor,
                    )
                    SeekBarStyle.GLOW -> drawGlowSeekBar(
                        fraction = fraction,
                        fillFactor = fillFactor,
                        dragProgress = dragProgress,
                        activeColor = effectiveActive,
                        inactiveColor = inactiveColor,
                        shownWindow = shownWindow,
                        windowAlpha = windowAlpha,
                        markerColor = markerColor,
                    )
                }
            }
        }
        // Floating scrub timestamp bubble (inspired by SantopimediaControl3.5):
        // occupies zero layout space so it never shifts player controls while dragging.
        if (durationMs > 0L) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                        layout(0, 0) {
                            val anchorX = (sliderWidthPx * lastDragFraction).roundToInt() - placeable.width / 2
                            val maxX = (sliderWidthPx - placeable.width).coerceAtLeast(0)
                            val clampedX = anchorX.coerceIn(0, maxX)
                            val yOffset = -placeable.height - 4.dp.roundToPx()
                            placeable.placeRelative(clampedX, yOffset)
                        }
                    },
            ) {
                AnimatedVisibility(
                    visible = dragging,
                    enter = fadeIn(tween(130)) + scaleIn(
                        initialScale = 0.84f,
                        animationSpec = tween(140, easing = FastOutSlowInEasing),
                        transformOrigin = TransformOrigin(0.5f, 1f),
                    ),
                    exit = fadeOut(tween(110)) + scaleOut(
                        targetScale = 0.84f,
                        animationSpec = tween(110),
                        transformOrigin = TransformOrigin(0.5f, 1f),
                    ),
                ) {
                    val scrubMs = (durationMs * lastDragFraction).toLong().coerceIn(0L, durationMs)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.80f))
                            .border(
                                width = 0.5.dp,
                                color = Color.White.copy(alpha = 0.22f),
                                shape = RoundedCornerShape(8.dp),
                            )
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = formatScrubTime(scrubMs),
                            color = Color.White,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
        // Composed only while switching or mixing. The infinite animation therefore costs no
        // frames during ordinary playback, and AnimatedVisibility lets it leave gracefully.
        AnimatedVisibility(
            visible = sheenVisible,
            // Grown out of the bar's own left end — where the progress fill
            // begins — instead of slid in from a third of its own width: the
            // capsule is full-bleed, so that slide started past the screen
            // edge and flew in from outside the display. Same duration and
            // curve as the fill's retraction, so the swap reads as one morph.
            enter = fadeIn(tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing)) +
                scaleIn(
                    animationSpec = tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing),
                    initialScale = 0f,
                    transformOrigin = TransformOrigin(0f, 0.5f),
                ),
            exit = fadeOut(tween(durationMillis = MORPH_MS, easing = FastOutSlowInEasing)),
        ) {
            // Outside the dodge, so in plain white rather than its grey ink.
            MixSheen(height = height, color = if (vibrant) Color.White.copy(alpha = 0.92f) else activeColor)
        }
    }
}

/**
 * Longer than Material 3's 500ms DecreasingAmplitudeAnimationSpec so the wave
 * finishes flattening completely to 0 before waveSpeed drops to 0.dp.
 */
private const val WAVY_PAUSE_SETTLE_GRACE_MS = 650L

private const val SHEEN_BAND_FRACTION = 0.34f

private fun DrawScope.drawTransitionWindowOverlay(
    window: ClosedFloatingPointRange<Float>?,
    windowAlpha: Float,
    markerColor: Color,
    top: Float,
    trackHeight: Float,
    radius: CornerRadius,
) {
    val activeWindow = window?.takeIf { windowAlpha > 0f } ?: return
    val from = size.width * activeWindow.start.coerceIn(0f, 1f)
    val to = size.width * activeWindow.endInclusive.coerceIn(0f, 1f)
    val span = to - from
    if (span <= 0f) return
    val feather = (span * WINDOW_FEATHER_SHARE)
        .coerceIn(WINDOW_FEATHER_MIN.toPx(), WINDOW_FEATHER_MAX.toPx())
        .coerceAtMost(span / 2f)
    val f = feather / span
    val full = markerColor.alpha * windowAlpha
    val ramp = (0..WINDOW_FEATHER_STEPS).map { step ->
        val t = step / WINDOW_FEATHER_STEPS.toFloat()
        t to markerColor.copy(alpha = full * t * t * (3f - 2f * t))
    }
    val stops = ramp.map { (t, c) -> f * t to c } +
        ramp.reversed().map { (t, c) -> 1f - f * t to c }
    drawRoundRect(
        brush = Brush.horizontalGradient(
            colorStops = stops.toTypedArray(),
            startX = from,
            endX = to,
        ),
        topLeft = Offset(0f, top),
        size = Size(size.width, trackHeight),
        cornerRadius = radius,
    )
}

private fun formatScrubTime(ms: Long): String {
    val totalSec = (ms / 1_000L).coerceAtLeast(0L)
    val h = totalSec / 3_600L
    val m = (totalSec % 3_600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/**
 * Dual-layer translucent sound waves rising gently above the played capsule bar
 * (inspired by SantopimediaControl3.5's multi-wave style), flattening smoothly
 * when paused.
 */
private fun DrawScope.drawMultiWaveSeekBar(
    fraction: Float,
    fillFactor: Float,
    dragProgress: Float,
    waveAmpFactor: Float,
    phase1: Float,
    phase2: Float,
    activeColor: Color,
    inactiveColor: Color,
    shownWindow: ClosedFloatingPointRange<Float>?,
    windowAlpha: Float,
    markerColor: Color,
) {
    val trackH = (4.6f + 2.0f * dragProgress).dp.toPx()
    val r = trackH / 2f
    // Anchor the baseline slightly below center so the dual waves have headroom above it.
    val baseY = size.height * 0.66f
    val topY = baseY - r
    val filledX = (size.width * fraction * fillFactor).coerceIn(0f, size.width)

    // Unplayed track
    drawRoundRect(
        color = inactiveColor,
        topLeft = Offset(0f, topY),
        size = Size(size.width, trackH),
        cornerRadius = CornerRadius(r),
    )
    drawTransitionWindowOverlay(
        window = shownWindow,
        windowAlpha = windowAlpha,
        markerColor = markerColor,
        top = topY,
        trackHeight = trackH,
        radius = CornerRadius(r),
    )

    if (filledX > 1f) {
        val maxAmp = (topY - 1.dp.toPx()).coerceAtLeast(0f)
        val amp = min(trackH * 1.45f, maxAmp) * waveAmpFactor
        if (amp > 0.5f && filledX > trackH) {
            val ramp = min(filledX * 0.45f, trackH * 5.0f).coerceAtLeast(1f)
            val freq1 = (2.0 * PI / 38.dp.toPx()).toFloat()
            val freq2 = (2.0 * PI / 54.dp.toPx()).toFloat()
            val stepPx = 2.dp.toPx().coerceAtLeast(2f)

            fun buildHump(freq: Float, phase: Float, scale: Float): Path {
                val p = Path()
                p.moveTo(0f, topY + r * 0.35f)
                var x = 0f
                while (x < filledX) {
                    val env = min(1f, x / ramp) * min(1f, (filledX - x) / ramp)
                    val wave = 0.5f + 0.5f * sin(x * freq + phase)
                    val y = topY - amp * scale * wave * env
                    p.lineTo(x, y)
                    x += stepPx
                }
                p.lineTo(filledX, topY + r * 0.35f)
                p.close()
                return p
            }

            drawPath(
                path = buildHump(freq1, phase1, 1.0f),
                color = activeColor.copy(alpha = (activeColor.alpha * 0.52f).coerceIn(0f, 1f)),
            )
            drawPath(
                path = buildHump(freq2, 1.7f - phase2, 0.78f),
                color = activeColor.copy(alpha = (activeColor.alpha * 0.32f).coerceIn(0f, 1f)),
            )
        }

        // Solid played capsule foundation
        drawRoundRect(
            color = activeColor,
            topLeft = Offset(0f, topY),
            size = Size(max(filledX, trackH * fillFactor).coerceAtMost(size.width), trackH),
            cornerRadius = CornerRadius(r),
        )

        // Subtle crisp bead at playhead
        if (fillFactor > 0.05f) {
            val dotR = (4.2f + 1.8f * dragProgress).dp.toPx()
            val dotX = filledX.coerceIn(dotR, (size.width - dotR).coerceAtLeast(dotR))
            drawCircle(
                color = activeColor.copy(alpha = (activeColor.alpha * fillFactor).coerceIn(0f, 1f)),
                radius = dotR,
                center = Offset(dotX, baseY),
            )
        }
    }
}

/**
 * SantopimediaControl3.5's signature capsule + tall vertical marker + fixed-grid
 * aligned rounded dashes for the unplayed track, trimmed cleanly right against
 * the vertical marker so dashes never crawl and never leave a wide blank hole.
 */
private fun DrawScope.drawDashedCapsuleSeekBar(
    fraction: Float,
    fillFactor: Float,
    dragProgress: Float,
    activeColor: Color,
    inactiveColor: Color,
    shownWindow: ClosedFloatingPointRange<Float>?,
    windowAlpha: Float,
    markerColor: Color,
) {
    val centerY = size.height / 2f
    val trackH = (4.6f + 2.2f * dragProgress).dp.toPx()
    val r = trackH / 2f
    val markerW = (4.0f + 1.2f * dragProgress).dp.toPx()
    val markerH = (16.0f + 4.0f * dragProgress).dp.toPx().coerceAtMost(size.height)
    val effectiveFraction = (fraction * fillFactor).coerceIn(0f, 1f)
    val markerX = SeekBarGeometry.thumbCenterX(effectiveFraction, size.width, markerW)
    val markerRight = (markerX + markerW / 2f).coerceAtMost(size.width)

    // Unplayed: fixed-grid rounded dashes trimmed flush at the marker's right edge.
    val dashW = 6.5.dp.toPx()
    val dashGap = 3.5.dp.toPx()
    val dashH = (trackH * 0.72f).coerceAtLeast(2.6.dp.toPx())
    val dashR = dashH / 2f
    val segments = SeekBarGeometry.computeDashedSegments(
        unplayedStartX = markerRight,
        widthPx = size.width,
        dashWidthPx = dashW,
        dashGapPx = dashGap,
        minSegmentWidthPx = 1.2.dp.toPx(),
    )
    for (seg in segments) {
        val midFraction = ((seg.left + seg.right) * 0.5f) / size.width
        val inWindow = shownWindow != null && windowAlpha > 0f && midFraction in shownWindow
        val dashColor = if (inWindow) {
            markerColor.copy(alpha = (markerColor.alpha * windowAlpha).coerceIn(inactiveColor.alpha, 1f))
        } else {
            inactiveColor.copy(alpha = (inactiveColor.alpha * 1.25f).coerceAtMost(0.55f))
        }
        val radius = min(dashR, seg.width / 2f)
        drawRoundRect(
            color = dashColor,
            topLeft = Offset(seg.left, centerY - dashR),
            size = Size(seg.width, dashH),
            cornerRadius = CornerRadius(radius),
        )
    }

    // Played capsule bar stopping at the marker centerline (never protrudes past the right edge).
    if (markerX > 0.5f && fillFactor > 0.01f) {
        drawRoundRect(
            color = activeColor,
            topLeft = Offset(0f, centerY - r),
            size = Size(markerX.coerceAtMost(size.width), trackH),
            cornerRadius = CornerRadius(r),
        )
    }

    // Crisp vertical pill playhead marker with clear cutout underneath to avoid double-alpha seam.
    if (fillFactor > 0.05f) {
        drawRoundRect(
            color = Color.Transparent,
            topLeft = Offset(markerX - markerW / 2f, centerY - markerH / 2f),
            size = Size(markerW, markerH),
            cornerRadius = CornerRadius(markerW / 2f),
            blendMode = BlendMode.Clear,
        )
        drawRoundRect(
            color = activeColor.copy(alpha = (activeColor.alpha * fillFactor).coerceIn(0f, 1f)),
            topLeft = Offset(markerX - markerW / 2f, centerY - markerH / 2f),
            size = Size(markerW, markerH),
            cornerRadius = CornerRadius(markerW / 2f),
        )
    }
}

/**
 * Forward arrow tip (→) at the playhead with tight fixed-grid circular dots
 * across the unplayed track (inspired by SantopimediaControl3.5's dotted + arrow style).
 */
private fun DrawScope.drawDottedArrowSeekBar(
    fraction: Float,
    fillFactor: Float,
    dragProgress: Float,
    activeColor: Color,
    inactiveColor: Color,
    shownWindow: ClosedFloatingPointRange<Float>?,
    windowAlpha: Float,
    markerColor: Color,
) {
    val centerY = size.height / 2f
    val trackH = (4.2f + 1.8f * dragProgress).dp.toPx()
    val r = trackH / 2f
    val effectiveFraction = (fraction * fillFactor).coerceIn(0f, 1f)
    val arrowSize = (5.4f + 1.5f * dragProgress).dp.toPx()
    val arrowStroke = (2.6f + 0.8f * dragProgress).dp.toPx()
    val filledX = (size.width * effectiveFraction).coerceIn(0f, size.width)
    val tipX = filledX.coerceIn(arrowSize, (size.width - arrowStroke * 0.5f).coerceAtLeast(arrowSize))
    val tipRightEdge = (tipX + arrowStroke * 0.5f).coerceAtMost(size.width)

    // Unplayed: tight fixed-grid circular dots right after the arrow tip.
    val dotR = 1.55.dp.toPx()
    val dotStep = 5.0.dp.toPx()
    val dotCenters = SeekBarGeometry.computeDottedCenters(
        tipRightEdgeX = tipRightEdge,
        widthPx = size.width,
        dotRadiusPx = dotR,
        dotStepPx = dotStep,
        minClearancePx = 1.0.dp.toPx(),
    )
    for (dotX in dotCenters) {
        val dotFrac = dotX / size.width
        val inWindow = shownWindow != null && windowAlpha > 0f && dotFrac in shownWindow
        val dotColor = if (inWindow) {
            markerColor.copy(alpha = (markerColor.alpha * windowAlpha).coerceIn(inactiveColor.alpha, 1f))
        } else {
            inactiveColor.copy(alpha = (inactiveColor.alpha * 1.35f).coerceAtMost(0.60f))
        }
        drawCircle(
            color = dotColor,
            radius = dotR,
            center = Offset(dotX, centerY),
        )
    }

    // Played solid bar tucked strictly behind the arrow apex (never protrudes past →).
    val barEnd = (tipX - arrowStroke * 0.65f).coerceAtLeast(0f)
    if (barEnd > 0.5f && fillFactor > 0.01f) {
        drawRoundRect(
            color = activeColor,
            topLeft = Offset(0f, centerY - r),
            size = Size(barEnd.coerceAtMost(size.width), trackH),
            cornerRadius = CornerRadius(r),
        )
    }

    // Forward-pointing rounded chevron/arrow tip
    if (fillFactor > 0.05f) {
        val tipColor = activeColor.copy(alpha = (activeColor.alpha * fillFactor).coerceIn(0f, 1f))
        drawLine(
            color = tipColor,
            start = Offset(tipX - arrowSize * 0.95f, centerY - arrowSize * 0.85f),
            end = Offset(tipX, centerY),
            strokeWidth = arrowStroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tipColor,
            start = Offset(tipX - arrowSize * 0.95f, centerY + arrowSize * 0.85f),
            end = Offset(tipX, centerY),
            strokeWidth = arrowStroke,
            cap = StrokeCap.Round,
        )
    }
}

private val WAVEFORM_PATTERN = floatArrayOf(
    0.34f, 0.56f, 0.42f, 0.78f, 0.92f, 0.61f, 0.48f, 0.85f, 0.67f, 0.39f,
    0.72f, 0.96f, 0.81f, 0.52f, 0.64f, 0.88f, 0.46f, 0.36f, 0.74f, 0.94f,
    0.68f, 0.55f, 0.83f, 0.49f, 0.76f, 0.98f, 0.71f, 0.44f, 0.62f, 0.86f,
    0.58f, 0.38f, 0.79f, 0.91f, 0.65f, 0.47f, 0.73f, 0.84f, 0.53f, 0.41f,
    0.69f, 0.82f, 0.54f, 0.36f,
)

private fun DrawScope.drawWaveformSeekBar(
    fraction: Float,
    fillFactor: Float,
    dragProgress: Float,
    activeColor: Color,
    inactiveColor: Color,
    markerColor: Color,
    shownWindow: ClosedFloatingPointRange<Float>?,
    windowAlpha: Float,
) {
    val barCount = WAVEFORM_PATTERN.size
    val slotW = size.width / barCount
    val barW = (slotW * 0.56f).coerceIn(2.dp.toPx(), 4.5.dp.toPx())
    val maxBarH = (14.5f + 4.5f * dragProgress).dp.toPx().coerceAtMost(size.height)
    val minBarH = 3.5.dp.toPx()
    val centerY = size.height / 2f
    val progressPos = fraction * fillFactor * barCount
    val radius = CornerRadius(barW / 2f)

    for (i in 0 until barCount) {
        val barFraction = (i + 0.5f) / barCount
        val inWindow = shownWindow != null && windowAlpha > 0f && barFraction in shownWindow
        val proximity = (1f - abs(progressPos - (i + 0.5f)) / 1.8f).coerceIn(0f, 1f)
        val lift = 1f + proximity * (0.18f + 0.12f * dragProgress)
        val barH = (maxBarH * WAVEFORM_PATTERN[i] * lift).coerceIn(minBarH, size.height)
        val left = i * slotW + (slotW - barW) / 2f
        val barColor = when {
            i + 0.5f <= progressPos -> activeColor
            inWindow -> markerColor.copy(alpha = (markerColor.alpha * windowAlpha).coerceIn(inactiveColor.alpha, 1f))
            else -> inactiveColor
        }
        drawRoundRect(
            color = barColor,
            topLeft = Offset(left, centerY - barH / 2f),
            size = Size(barW, barH),
            cornerRadius = radius,
        )
    }
}

private fun DrawScope.drawDotSeekBar(
    fraction: Float,
    fillFactor: Float,
    dragProgress: Float,
    activeColor: Color,
    inactiveColor: Color,
    shownWindow: ClosedFloatingPointRange<Float>?,
    windowAlpha: Float,
    markerColor: Color,
) {
    val centerY = size.height / 2f
    val trackH = (3.6f + 1.6f * dragProgress).dp.toPx()
    val radius = CornerRadius(trackH / 2f)
    val top = centerY - trackH / 2f

    drawRoundRect(
        color = inactiveColor,
        topLeft = Offset(0f, top),
        size = Size(size.width, trackH),
        cornerRadius = radius,
    )
    drawTransitionWindowOverlay(shownWindow, windowAlpha, markerColor, top, trackH, radius)

    val filled = (size.width * fraction * fillFactor).coerceIn(0f, size.width)
    if (filled > 0f) {
        drawRoundRect(
            color = activeColor,
            topLeft = Offset(0f, top),
            size = Size(filled.coerceAtLeast(trackH * fillFactor).coerceAtMost(size.width), trackH),
            cornerRadius = radius,
        )
    }
    if (fillFactor > 0.05f) {
        val thumbR = (6.0f + 2.5f * dragProgress).dp.toPx().coerceAtMost(size.height / 2f)
        val thumbX = filled.coerceIn(thumbR, (size.width - thumbR).coerceAtLeast(thumbR))
        if (dragProgress > 0.02f) {
            drawCircle(
                color = activeColor.copy(alpha = 0.24f * dragProgress),
                radius = (thumbR + 4.dp.toPx()).coerceAtMost(size.height / 2f),
                center = Offset(thumbX, centerY),
            )
        }
        drawCircle(
            color = activeColor.copy(alpha = (activeColor.alpha * fillFactor).coerceIn(0f, 1f)),
            radius = thumbR,
            center = Offset(thumbX, centerY),
        )
    }
}

private fun DrawScope.drawGlowSeekBar(
    fraction: Float,
    fillFactor: Float,
    dragProgress: Float,
    activeColor: Color,
    inactiveColor: Color,
    shownWindow: ClosedFloatingPointRange<Float>?,
    windowAlpha: Float,
    markerColor: Color,
) {
    val centerY = size.height / 2f
    val trackH = (4.6f + 2.2f * dragProgress).dp.toPx()
    val radius = CornerRadius(trackH / 2f)
    val top = centerY - trackH / 2f

    drawRoundRect(
        color = inactiveColor,
        topLeft = Offset(0f, top),
        size = Size(size.width, trackH),
        cornerRadius = radius,
    )
    drawTransitionWindowOverlay(shownWindow, windowAlpha, markerColor, top, trackH, radius)

    val filled = (size.width * fraction * fillFactor).coerceIn(0f, size.width)
    if (filled > 1f) {
        // Soft outer luminous halo around the played beam
        val haloH = (trackH + (6.5f + 3f * dragProgress).dp.toPx()).coerceAtMost(size.height)
        drawRoundRect(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    activeColor.copy(alpha = 0.14f),
                    activeColor.copy(alpha = 0.34f),
                ),
                startX = 0f,
                endX = filled,
            ),
            topLeft = Offset(0f, centerY - haloH / 2f),
            size = Size(filled, haloH),
            cornerRadius = CornerRadius(haloH / 2f),
        )
        // Brightening gradient core
        drawRoundRect(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    activeColor.copy(alpha = (activeColor.alpha * 0.72f).coerceIn(0f, 1f)),
                    Color.White.copy(alpha = (activeColor.alpha * 1.05f).coerceIn(0f, 1f)),
                ),
                startX = 0f,
                endX = filled,
            ),
            topLeft = Offset(0f, top),
            size = Size(filled.coerceAtLeast(trackH * fillFactor).coerceAtMost(size.width), trackH),
            cornerRadius = radius,
        )
        // Pulsing light orb at the playhead tip
        val orbR = (8.5f + 2.5f * dragProgress).dp.toPx().coerceAtMost(size.height / 2f)
        val orbX = filled.coerceIn(orbR * 0.4f, size.width - orbR * 0.4f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.White.copy(alpha = 0.95f * fillFactor),
                    activeColor.copy(alpha = 0.42f * fillFactor),
                    Color.Transparent,
                ),
                center = Offset(orbX, centerY),
                radius = orbR,
            ),
            radius = orbR,
            center = Offset(orbX, centerY),
        )
    }
}

/** Share of the Automix window each feathered end takes, before the limits below. */
private const val WINDOW_FEATHER_SHARE = 0.4f

/** Shortest feather, so a narrow window still dissolves rather than ends. */
private val WINDOW_FEATHER_MIN = 6.dp

/** Longest feather, so a long blend still reads as a stretch rather than a smudge. */
private val WINDOW_FEATHER_MAX = 40.dp

/** Gradient stops per feather; enough that the smoothstep has no visible facets. */
private const val WINDOW_FEATHER_STEPS = 6

/** How long the Automix window takes to fade in or out. */
private const val WINDOW_FADE_MS = 500

/**
 * One beat clock for everything that pulses with an Automix blend — the seek bar's fill and
 * the "Mixing" label — so the two can never drift out of step with each other.
 *
 * Every value here is snapshot state meant to be read in draw or a graphics layer, where a
 * change costs a redraw rather than a recomposition.
 */
@Stable
class MixPulse internal constructor(private val blend: () -> MixBlend?) {
    /**
     * Whether a blend is running right now. Derived, so composition that reads it recomposes
     * when a blend starts or ends — not every time the blend's beat grid is republished.
     */
    val active: Boolean by derivedStateOf { blend() != null }

    /** Whether the blend is playing; a paused one lets the pulse settle and the clock stop. */
    internal val playing: Boolean by derivedStateOf { blend()?.playing == true }

    internal val coverAnim = Animatable(0f)
    internal val depthAnim = Animatable(0f)
    internal var level by mutableFloatStateOf(0f)

    /** Kept across restarts of the clock, so a blend ending never jumps the phase. */
    internal var phase = 0.0
    internal var locked = false

    /** 0..1: how far the blend has claimed the bar and the label, eased in and out. */
    val cover: Float get() = coverAnim.value

    /**
     * [fullAlpha] as the pulse modulates it: [fullAlpha] on the beat, [PULSE_REST] of it at the
     * half-beat, and [fullAlpha] throughout whenever the pulse is faded out or switched off.
     */
    fun alpha(fullAlpha: Float, restShare: Float = PULSE_REST): Float {
        val rest = fullAlpha * restShare
        val pulsed = rest + (fullAlpha - rest) * level
        return fullAlpha + (pulsed - fullAlpha) * depthAnim.value
    }

    internal fun blendNow(): MixBlend? = blend()
}

/**
 * Runs the beat clock for [mixBlend]. [enabled] off (reduced motion) keeps the cover — the bar
 * still fills and the label still shows — but holds them steady instead of pulsing.
 */
@Composable
fun rememberMixPulse(mixBlend: () -> MixBlend?, enabled: Boolean): MixPulse {
    val current by rememberUpdatedState(mixBlend)
    val pulse = remember { MixPulse { current() } }
    val active = pulse.active
    val playing = pulse.playing
    LaunchedEffect(active, playing, enabled) {
        launch {
            pulse.coverAnim.animateTo(
                if (active) 1f else 0f,
                tween(durationMillis = COVER_MS, easing = FastOutSlowInEasing),
            )
        }
        launch {
            // Paused mid-blend, the pulse settles to a steady bar rather than beating on
            // over silence — and the frame clock below gets to stop.
            pulse.depthAnim.animateTo(
                if (active && playing && enabled) 1f else 0f,
                tween(durationMillis = PULSE_FADE_MS, easing = FastOutSlowInEasing),
            )
        }
        if (!enabled) return@LaunchedEffect
        // The pulse's own beat clock. The blend publishes a beat anchor every fade tick, and
        // each one is re-derived from player positions that wobble by a few tens of ms — drawn
        // straight, that wobble is the pulse lurching. So this runs a free phase at the blend's
        // tempo and only leans toward the published anchor a little each frame: it follows a
        // real tempo change or the grid moving to the other song within a fraction of a
        // second, and never visibly jumps. Runs until the pulse has faded out after the blend.
        var last = System.nanoTime()
        while ((active && playing) || pulse.depthAnim.value > 0f) {
            withFrameNanos {
                val now = System.nanoTime()
                val dt = (now - last).coerceIn(0L, MAX_FRAME_NANOS)
                last = now
                val blend = pulse.blendNow()
                val beatNanos = blend?.beatMs?.takeIf { it > 0f }?.let { it * 1_000_000.0 }
                var phase = pulse.phase
                if (beatNanos != null && blend != null) {
                    phase += dt / beatNanos
                    val target = Math.floorMod(now - blend.beatAnchorNanos, beatNanos.toLong()) / beatNanos
                    // Shortest way round the circle to where the beat should be. The very first
                    // lock snaps — nothing is showing yet — and every one after only leans.
                    val error = ((target - phase) % 1.0 + 1.5) % 1.0 - 0.5
                    phase += if (pulse.locked) error * PHASE_PULL else error
                    pulse.locked = true
                } else {
                    // No tempo known, or the blend just ended: a slow breath from wherever the
                    // phase already is, which the depth fade then takes away.
                    phase += dt / BREATH_NANOS
                    if (blend != null) pulse.locked = false
                }
                phase -= kotlin.math.floor(phase)
                pulse.phase = phase
                pulse.level = beatShape(phase.toFloat())
            }
        }
        pulse.locked = false
    }
    return pulse
}

/** How long the fill takes to glide out to full width, and back, around a blend. */
private const val COVER_MS = 700

/** How long the beat pulse takes to swell in as a blend starts and settle as it ends. */
private const val PULSE_FADE_MS = 900

/** Opacity between beats, as a share of the fill's own: low enough to read, never gone. */
private const val PULSE_REST = 0.1f

/** Share of the remaining phase error corrected each frame; small enough to be invisible. */
private const val PHASE_PULL = 0.06

/** Breathing period when neither track's tempo is known. */
private const val BREATH_NANOS = 1_800_000_000.0

/** A dropped frame or a backgrounded app must not fling the phase forward. */
private const val MAX_FRAME_NANOS = 100_000_000L

/**
 * The pulse's brightness through one beat, 0..1: a raised cosine squared, peaking on the
 * beat and easing to nothing at the half-beat. Smooth in value and slope everywhere, so
 * there is no edge in it for the eye to catch — a breath on each beat rather than a flash.
 */
private fun beatShape(phase: Float): Float {
    val c = 0.5f + 0.5f * cos(2f * PI.toFloat() * phase)
    return c * c
}

/** Length of one morph step — entry, fill retraction, fill return, exit — all on the same curve. */
private const val MORPH_MS = 450

/** Shortest time the sheen stays up, so even an instant switch still plays its morph. */
private const val LOADING_MIN_MS = 600L

/**
 * A highlight sweeping the bar's full thickness — played *and* unplayed
 * alike — about once a second, at the progress fill's own brightness.
 *
 * Loading has no measurable fraction to draw, so an indeterminate indicator
 * has to draw *something*: the usual choice is a thin line claiming a
 * sliver of the scrubber's height, which reads as a second, lesser bar
 * growing out of the first. This band instead takes the whole thickness the
 * scrubber already occupies and moves along it, so the wait looks like the
 * bar itself moving rather than an alien element parked on top — no gap, no
 * slot, no shifting of the controls below it.
 *
 * One pass a second rather than the old two: any faster and the band is a
 * strobe the eye tracks instead of a wait it can ignore. The pass reverses
 * at each edge rather than restarting from the far one.
 */
@Composable
private fun MixSheen(height: Dp, color: Color) {
    val transition = rememberInfiniteTransition(label = "mixSheen")
    val phase by transition.animateFloat(
        initialValue = -SHEEN_BAND_FRACTION,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
            // Reverses rather than restarting: a restart teleports the band
            // back to the far edge every second, which is a hitch the eye
            // catches each time. Ping-pong has no edge to fall off.
            repeatMode = RepeatMode.Reverse,
        ),
        label = "mixSheenPhase",
    )
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(height),
    ) {
        val band = size.width * SHEEN_BAND_FRACTION
        val x = phase * size.width
        drawRoundRect(
            brush = Brush.horizontalGradient(
                colorStops = arrayOf(
                    0f to Color.Transparent,
                    0.5f to color,
                    1f to Color.Transparent,
                ),
                startX = x,
                endX = x + band,
            ),
            size = Size(size.width, size.height),
            // The band is clipped to the same capsule the track is drawn
            // with: a plain rect bared square corners wherever the sweep
            // crossed the rounded ends.
            cornerRadius = CornerRadius(size.height / 2f),
        )
    }
}
