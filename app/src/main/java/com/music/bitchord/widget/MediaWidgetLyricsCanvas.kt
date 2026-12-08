package com.music.bitchord.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.res.ResourcesCompat
import com.music.bitchord.R
import kotlin.math.roundToInt

/**
 * Pure animation math for the home-screen widget lyrics stage, separated so
 * JVM unit tests can verify transition modes and interpolation curves without
 * Android Canvas dependencies.
 */
internal object WidgetLyricTransitionMath {

    /** Cubic ease-out matching the crisp vertical glide in One UI / Apple Music widgets. */
    fun easeOutCubic(t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        val inv = 1f - clamped
        return 1f - inv * inv * inv
    }

    fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    /**
     * Whether advancing from `(prevCurrent, prevNext)` to `(newCurrent, newNext)`
     * should run the 3-line promotion choreography where [prevNext] rises into the
     * primary hero slot while growing and brightening.
     */
    fun isLinePromotion(
        prevCurrent: String,
        prevNext: String,
        newCurrent: String,
    ): Boolean = prevCurrent.isNotBlank() &&
        newCurrent.isNotBlank() &&
        prevCurrent != newCurrent &&
        prevNext.isNotBlank() &&
        prevNext == newCurrent

    /** Animation frame timestamps (progress 0..1) for the ~290ms slide-up glide. */
    val ANIMATION_FRACTIONS: FloatArray = floatArrayOf(
        0.12f, 0.24f, 0.37f, 0.50f, 0.63f, 0.75f, 0.86f, 0.94f, 1.0f,
    )

    const val FRAME_DELAY_MS: Long = 32L
}

/**
 * Renders the live lyrics region of BitChord's home-screen widgets (4×2 wide,
 * 2×2 compact, and 4×1 pill) into a crisp transparent bitmap so RemoteViews
 * can run true 3-line slide-up + font-size promotion + crossfade animations
 * via [android.appwidget.AppWidgetManager.partiallyUpdateAppWidget].
 */
internal object MediaWidgetLyricsCanvas {

    enum class Style {
        /** 4×2 / 4×3 wide card: hero 21sp bold current line + 14sp muted next line. */
        WIDE,
        /** 2×2 compact card: 16.5sp bold current line + 12sp muted next line. */
        COMPACT,
        /** 4×1 capsule pill: single-line 15.5sp bold sliding lyric. */
        PILL,
    }

    data class StageSpec(
        val style: Style,
        val widthDp: Float,
        val heightDp: Float,
        val widthPx: Int,
        val heightPx: Int,
        /** Pixels per dp of the stage bitmap (matches RemoteViews fitXY aspect 1:1). */
        val pxPerDp: Float,
    )

    @Volatile
    private var boldTypeface: Typeface? = null

    @Volatile
    private var mediumTypeface: Typeface? = null

    fun measureStage(
        style: Style,
        stageWidthDp: Float,
        stageHeightDp: Float,
        density: Float,
    ): StageSpec {
        val safeW = stageWidthDp.coerceAtLeast(64f)
        val safeH = stageHeightDp.coerceAtLeast(20f)
        val rawW = safeW * density
        val rawH = safeH * density
        val maxW = when (style) {
            Style.WIDE -> MAX_WIDE_STAGE_WIDTH_PX
            Style.COMPACT -> MAX_COMPACT_STAGE_WIDTH_PX
            Style.PILL -> MAX_PILL_STAGE_WIDTH_PX
        }
        val maxH = when (style) {
            Style.WIDE -> MAX_WIDE_STAGE_HEIGHT_PX
            Style.COMPACT -> MAX_COMPACT_STAGE_HEIGHT_PX
            Style.PILL -> MAX_PILL_STAGE_HEIGHT_PX
        }
        val scale = minOf(1f, maxW / rawW, maxH / rawH)
        val widthPx = (rawW * scale).roundToInt().coerceAtLeast(16)
        val heightPx = (rawH * scale).roundToInt().coerceAtLeast(16)
        return StageSpec(
            style = style,
            widthDp = safeW,
            heightDp = safeH,
            widthPx = widthPx,
            heightPx = heightPx,
            pxPerDp = widthPx / safeW,
        )
    }

    /**
     * Draws one frame of the lyrics stage at animation progress [progress] (`0f..1f`).
     * Passing `progress = 1f` (or `prevCurrent == null`) draws the crisp settled state.
     */
    fun renderFrame(
        context: Context,
        spec: StageSpec,
        currentLyric: String,
        nextLyric: String,
        prevCurrentLyric: String? = null,
        prevNextLyric: String? = null,
        progress: Float = 1f,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(spec.widthPx, spec.heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bold = loadBoldTypeface(context)
        val medium = loadMediumTypeface(context)
        val t = progress.coerceIn(0f, 1f)

        when (spec.style) {
            Style.PILL -> drawPillFrame(
                canvas = canvas,
                spec = spec,
                bold = bold,
                currentLyric = currentLyric,
                nextLyric = nextLyric,
                prevCurrentLyric = prevCurrentLyric,
                progress = t,
            )
            Style.WIDE, Style.COMPACT -> drawTwoLineFrame(
                canvas = canvas,
                spec = spec,
                bold = bold,
                medium = medium,
                currentLyric = currentLyric,
                nextLyric = nextLyric,
                prevCurrentLyric = prevCurrentLyric,
                prevNextLyric = prevNextLyric,
                progress = t,
            )
        }
        return bitmap
    }

    private fun drawPillFrame(
        canvas: Canvas,
        spec: StageSpec,
        bold: Typeface,
        currentLyric: String,
        nextLyric: String,
        prevCurrentLyric: String?,
        progress: Float,
    ) {
        val displayNew = currentLyric.ifBlank { if (nextLyric.isNotBlank()) "♪ $nextLyric" else "" }
        if (displayNew.isEmpty()) return
        val displayPrev = prevCurrentLyric?.takeIf { it.isNotBlank() && it != displayNew }

        val textSizePx = (15.5f * spec.pxPerDp).coerceAtMost(spec.heightPx * 0.72f)
        val paint = createTextPaint(bold, textSizePx, 255, shadow = true, pxPerDp = spec.pxPerDp)
        val newLayout = buildLayout(displayNew, paint, spec.widthPx, maxLines = 1)
        val settledY = ((spec.heightPx - newLayout.height) / 2f).coerceAtLeast(0f)

        if (displayPrev == null || progress >= 0.999f) {
            canvas.drawLayoutAt(newLayout, 0f, settledY)
            return
        }

        val eased = WidgetLyricTransitionMath.easeOutCubic(progress)
        val travel = spec.heightPx * 0.65f

        val outAlpha = ((1f - eased * 1.3f).coerceIn(0f, 1f) * 255f).roundToInt()
        if (outAlpha > 4) {
            val outPaint = createTextPaint(bold, textSizePx, outAlpha, shadow = false, pxPerDp = spec.pxPerDp)
            val outLayout = buildLayout(displayPrev, outPaint, spec.widthPx, maxLines = 1)
            val outY = settledY - travel * eased
            canvas.drawLayoutAt(outLayout, 0f, outY)
        }

        val inAlpha = (eased * 255f).roundToInt().coerceIn(0, 255)
        if (inAlpha > 4) {
            val inPaint = createTextPaint(bold, textSizePx, inAlpha, shadow = true, pxPerDp = spec.pxPerDp)
            val inLayout = buildLayout(displayNew, inPaint, spec.widthPx, maxLines = 1)
            val inY = settledY + travel * (1f - eased)
            canvas.drawLayoutAt(inLayout, 0f, inY)
        }

        applyVerticalEdgeFade(canvas, spec.widthPx, spec.heightPx, (spec.heightPx * 0.14f).coerceAtLeast(2f))
    }

    private fun drawTwoLineFrame(
        canvas: Canvas,
        spec: StageSpec,
        bold: Typeface,
        medium: Typeface,
        currentLyric: String,
        nextLyric: String,
        prevCurrentLyric: String?,
        prevNextLyric: String?,
        progress: Float,
    ) {
        val isWide = spec.style == Style.WIDE
        val heroSp = if (isWide) 21.5f else 16.5f
        val compactHeroSp = if (isWide) 18.0f else 14.0f
        val nextSp = if (isWide) 14.0f else 12.0f
        val gapPx = (if (isWide) 6.5f else 4.5f) * spec.pxPerDp
        val padY = (if (isWide) 3f else 2f) * spec.pxPerDp

        val hasCurrent = currentLyric.isNotBlank()
        val activeText = if (hasCurrent) currentLyric else "♪  ···"
        val activeMaxAlpha = if (hasCurrent) 255 else 155
        val nextMaxAlpha = 148 // ~58% white matching reference card

        val heroPx = heroSp * spec.pxPerDp
        val compactHeroPx = compactHeroSp * spec.pxPerDp
        val nextPx = nextSp * spec.pxPerDp

        val currentLayout = buildAdaptiveHeroLayout(
            text = activeText,
            typeface = bold,
            heroPx = heroPx,
            compactHeroPx = compactHeroPx,
            alpha = activeMaxAlpha,
            widthPx = spec.widthPx,
            maxHeightPx = (spec.heightPx - nextPx * 1.4f - gapPx - padY * 2f).coerceAtLeast(heroPx * 1.2f),
            pxPerDp = spec.pxPerDp,
        )
        val nextPaint = createTextPaint(medium, nextPx, nextMaxAlpha, shadow = false, pxPerDp = spec.pxPerDp)
        val nextLayout = if (nextLyric.isNotBlank()) {
            buildLayout(nextLyric, nextPaint, spec.widthPx, maxLines = 1)
        } else {
            null
        }

        val totalBlockH = currentLayout.height + (nextLayout?.let { gapPx + it.height } ?: 0f)
        val settledCurrentY = ((spec.heightPx - totalBlockH) / 2f).coerceAtLeast(padY)
        val settledNextY = settledCurrentY + currentLayout.height + gapPx

        val prevText = prevCurrentLyric.orEmpty()
        val prevNext = prevNextLyric.orEmpty()
        val shouldAnimate = progress < 0.999f && prevText.isNotBlank() && prevText != currentLyric

        if (!shouldAnimate) {
            canvas.drawLayoutAt(currentLayout, 0f, settledCurrentY)
            if (nextLayout != null && settledNextY < spec.heightPx - 2f) {
                canvas.drawLayoutAt(nextLayout, 0f, settledNextY)
            }
            return
        }

        val eased = WidgetLyricTransitionMath.easeOutCubic(progress)
        val promotion = WidgetLyricTransitionMath.isLinePromotion(prevText, prevNext, currentLyric)

        if (promotion) {
            // Exact 3-line choreography from reference video:
            // 1) Previous current line slides up and fades out
            // 2) Previous next line rises from secondary slot into hero slot while growing & brightening
            // 3) New next line slides up and fades into the secondary slot
            val prevHeroLayout = buildAdaptiveHeroLayout(
                text = prevText,
                typeface = bold,
                heroPx = heroPx,
                compactHeroPx = compactHeroPx,
                alpha = 255,
                widthPx = spec.widthPx,
                maxHeightPx = (spec.heightPx - nextPx * 1.4f - gapPx - padY * 2f).coerceAtLeast(heroPx * 1.2f),
                pxPerDp = spec.pxPerDp,
            )
            val prevBlockH = prevHeroLayout.height + gapPx + (nextLayout?.height ?: nextPx.roundToInt())
            val prevSettledY = ((spec.heightPx - prevBlockH) / 2f).coerceAtLeast(padY)
            val promotedStartY = (prevSettledY + prevHeroLayout.height + gapPx)
                .coerceAtMost(spec.heightPx - nextPx)
            val travelPx = (promotedStartY - settledCurrentY).coerceIn(nextPx * 1.2f, spec.heightPx * 0.65f)

            // 1. Outgoing hero line
            val outAlpha = ((1f - eased * 1.25f).coerceIn(0f, 1f) * 255f).roundToInt()
            if (outAlpha > 4) {
                val outLayout = buildAdaptiveHeroLayout(
                    text = prevText,
                    typeface = bold,
                    heroPx = heroPx,
                    compactHeroPx = compactHeroPx,
                    alpha = outAlpha,
                    widthPx = spec.widthPx,
                    maxHeightPx = (spec.heightPx - nextPx * 1.4f - gapPx - padY * 2f).coerceAtLeast(heroPx * 1.2f),
                    pxPerDp = spec.pxPerDp,
                    shadow = false,
                )
                val outY = WidgetLyricTransitionMath.lerp(prevSettledY, prevSettledY - travelPx * 0.95f, eased)
                val outScale = WidgetLyricTransitionMath.lerp(1f, 0.92f, eased)
                canvas.save()
                canvas.translate(0f, outY)
                canvas.scale(outScale, outScale)
                outLayout.draw(canvas)
                canvas.restore()
            }

            // 2. Promoted line rising from next-slot -> hero-slot with smooth size & alpha growth
            val promoAlpha = WidgetLyricTransitionMath.lerp(nextMaxAlpha.toFloat(), activeMaxAlpha.toFloat(), eased)
                .roundToInt()
                .coerceIn(0, 255)
            val promoLayout = buildAdaptiveHeroLayout(
                text = activeText,
                typeface = bold,
                heroPx = heroPx,
                compactHeroPx = compactHeroPx,
                alpha = promoAlpha,
                widthPx = spec.widthPx,
                maxHeightPx = (spec.heightPx - nextPx * 1.4f - gapPx - padY * 2f).coerceAtLeast(heroPx * 1.2f),
                pxPerDp = spec.pxPerDp,
            )
            val promoY = WidgetLyricTransitionMath.lerp(promotedStartY, settledCurrentY, eased)
            val startScale = (nextPx / promoLayout.paint.textSize).coerceIn(0.64f, 0.86f)
            val promoScale = WidgetLyricTransitionMath.lerp(startScale, 1f, eased)
            canvas.save()
            canvas.translate(0f, promoY)
            canvas.scale(promoScale, promoScale)
            promoLayout.draw(canvas)
            canvas.restore()

            // 3. Incoming next line sliding gently into bottom slot
            if (nextLyric.isNotBlank()) {
                val inFactor = ((eased - 0.14f) / 0.86f).coerceIn(0f, 1f)
                val inAlpha = (inFactor * nextMaxAlpha).roundToInt()
                if (inAlpha > 4) {
                    val inPaint = createTextPaint(medium, nextPx, inAlpha, shadow = false, pxPerDp = spec.pxPerDp)
                    val inNextLayout = buildLayout(nextLyric, inPaint, spec.widthPx, maxLines = 1)
                    val inY = WidgetLyricTransitionMath.lerp(settledNextY + travelPx * 0.72f, settledNextY, eased)
                    canvas.drawLayoutAt(inNextLayout, 0f, inY)
                }
            }
        } else {
            // Non-consecutive jump (e.g., seek or intro -> first line): clean slide-up crossfade.
            val travelPx = heroPx * 0.85f
            val outAlpha = ((1f - eased * 1.5f).coerceIn(0f, 1f) * 220f).roundToInt()
            if (outAlpha > 4) {
                val outLayout = buildAdaptiveHeroLayout(
                    text = prevText,
                    typeface = bold,
                    heroPx = heroPx,
                    compactHeroPx = compactHeroPx,
                    alpha = outAlpha,
                    widthPx = spec.widthPx,
                    maxHeightPx = (spec.heightPx - nextPx * 1.4f - gapPx - padY * 2f).coerceAtLeast(heroPx * 1.2f),
                    pxPerDp = spec.pxPerDp,
                    shadow = false,
                )
                canvas.drawLayoutAt(outLayout, 0f, settledCurrentY - travelPx * 0.65f * eased)
            }

            val inCurrentAlpha = (eased * activeMaxAlpha).roundToInt().coerceIn(0, 255)
            val inCurrentLayout = buildAdaptiveHeroLayout(
                text = activeText,
                typeface = bold,
                heroPx = heroPx,
                compactHeroPx = compactHeroPx,
                alpha = inCurrentAlpha,
                widthPx = spec.widthPx,
                maxHeightPx = (spec.heightPx - nextPx * 1.4f - gapPx - padY * 2f).coerceAtLeast(heroPx * 1.2f),
                pxPerDp = spec.pxPerDp,
            )
            val offsetY = travelPx * 0.65f * (1f - eased)
            canvas.drawLayoutAt(inCurrentLayout, 0f, settledCurrentY + offsetY)
            if (nextLyric.isNotBlank()) {
                val inNextAlpha = (eased * nextMaxAlpha).roundToInt().coerceIn(0, 255)
                if (inNextAlpha > 4) {
                    val inNextPaint = createTextPaint(medium, nextPx, inNextAlpha, shadow = false, pxPerDp = spec.pxPerDp)
                    val inNextLayout = buildLayout(nextLyric, inNextPaint, spec.widthPx, maxLines = 1)
                    canvas.drawLayoutAt(inNextLayout, 0f, settledNextY + offsetY)
                }
            }
        }

        // Soft edge dissolve at top and bottom so moving lines never hard-clip mid-glide.
        applyVerticalEdgeFade(canvas, spec.widthPx, spec.heightPx, (7f * spec.pxPerDp).coerceAtLeast(4f))
    }

    private fun buildAdaptiveHeroLayout(
        text: String,
        typeface: Typeface,
        heroPx: Float,
        compactHeroPx: Float,
        alpha: Int,
        widthPx: Int,
        maxHeightPx: Float,
        pxPerDp: Float,
        shadow: Boolean = true,
    ): StaticLayout {
        val fullPaint = createTextPaint(typeface, heroPx, alpha, shadow = shadow, pxPerDp = pxPerDp)
        val fullLayout = buildLayout(text, fullPaint, widthPx, maxLines = 2)
        if (fullLayout.lineCount <= 1 || fullLayout.height <= maxHeightPx) {
            return fullLayout
        }
        val compactPaint = createTextPaint(typeface, compactHeroPx, alpha, shadow = shadow, pxPerDp = pxPerDp)
        return buildLayout(text, compactPaint, widthPx, maxLines = 2)
    }

    private fun createTextPaint(
        typeface: Typeface,
        textSizePx: Float,
        alpha: Int,
        shadow: Boolean,
        pxPerDp: Float,
    ): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        this.typeface = typeface
        this.textSize = textSizePx
        color = Color.argb(alpha.coerceIn(0, 255), 255, 255, 255)
        if (shadow && alpha > 40) {
            val shadowAlpha = ((alpha / 255f) * 85f).roundToInt().coerceIn(0, 255)
            setShadowLayer(
                2.5f * pxPerDp,
                0f,
                1f * pxPerDp,
                Color.argb(shadowAlpha, 0, 0, 0),
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun buildLayout(
        text: String,
        paint: TextPaint,
        widthPx: Int,
        maxLines: Int,
    ): StaticLayout {
        val safeWidth = widthPx.coerceAtLeast(8)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            StaticLayout.Builder.obtain(text, 0, text.length, paint, safeWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.06f)
                .setIncludePad(false)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setMaxLines(maxLines)
                .build()
        } else {
            StaticLayout(text, paint, safeWidth, Layout.Alignment.ALIGN_NORMAL, 1.06f, 0f, false)
        }
    }

    private fun Canvas.drawLayoutAt(layout: StaticLayout, x: Float, y: Float) {
        save()
        translate(x, y)
        layout.draw(this)
        restore()
    }

    private fun applyVerticalEdgeFade(canvas: Canvas, widthPx: Int, heightPx: Int, fadePx: Float) {
        val clampedFade = fadePx.coerceAtMost(heightPx * 0.25f)
        if (clampedFade < 1f) return
        val topRatio = (clampedFade / heightPx).coerceIn(0.01f, 0.25f)
        val bottomRatio = (1f - topRatio).coerceIn(0.75f, 0.99f)
        val maskPaint = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = LinearGradient(
                0f, 0f, 0f, heightPx.toFloat(),
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.WHITE,
                    Color.WHITE,
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, topRatio, bottomRatio, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), maskPaint)
    }

    private fun loadBoldTypeface(context: Context): Typeface {
        boldTypeface?.let { return it }
        val loaded = runCatching { ResourcesCompat.getFont(context, R.font.sf_pro_display_bold) }.getOrNull()
            ?: Typeface.DEFAULT_BOLD
        boldTypeface = loaded
        return loaded
    }

    private fun loadMediumTypeface(context: Context): Typeface {
        mediumTypeface?.let { return it }
        val loaded = runCatching { ResourcesCompat.getFont(context, R.font.sf_pro_display_medium) }.getOrNull()
            ?: Typeface.DEFAULT
        mediumTypeface = loaded
        return loaded
    }

    private const val MAX_WIDE_STAGE_WIDTH_PX = 640f
    private const val MAX_WIDE_STAGE_HEIGHT_PX = 220f
    private const val MAX_COMPACT_STAGE_WIDTH_PX = 360f
    private const val MAX_COMPACT_STAGE_HEIGHT_PX = 180f
    private const val MAX_PILL_STAGE_WIDTH_PX = 520f
    private const val MAX_PILL_STAGE_HEIGHT_PX = 72f
}
