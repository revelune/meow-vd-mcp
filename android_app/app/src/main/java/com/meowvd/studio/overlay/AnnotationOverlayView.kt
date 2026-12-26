package com.meowvd.studio.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Transparent non-interactive overlay [View] that renders active [AnnotationItem]s
 * from [AnnotationManager] with anti-aliased strokes, dual light/dark legibility halos,
 * filled arrowheads, rounded pill callouts, and 600ms TTL fade-out.
 *
 * Frame invalidation is scheduled strictly while active annotations exist so idle CPU stays at zero.
 */
class AnnotationOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val minCircleRadiusPx = dp(4f)
    private val pillPadH = dp(10f)
    private val pillPadV = dp(5f)
    private val pillCornerRadius = dp(10f)
    private val pillGap = dp(8f)
    private val screenMargin = dp(8f)
    private val pillBorderWidth = dp(1.5f)
    private val glowExtraPx = dp(5f)
    private val outlineExtraPx = dp(1.8f)

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            13f,
            resources.displayMetrics
        )
        isFakeBoldText = true
    }

    private val tempRect = RectF()
    private val arrowPath = Path()

    private var cachedItems: List<AnnotationItem> = emptyList()
    private var viewScope: CoroutineScope? = null
    private var collectJob: Job? = null
    private var prunePosted: Boolean = false

    private val tickRunnable = Runnable {
        if (isAttachedToWindow && cachedItems.isNotEmpty()) {
            invalidate()
        }
    }

    private val pruneRunnable = Runnable {
        prunePosted = false
        AnnotationManager.activeAnnotations(System.currentTimeMillis())
    }

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        cancelObservers()

        cachedItems = AnnotationManager.activeAnnotations(System.currentTimeMillis())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        viewScope = scope
        collectJob = scope.launch {
            AnnotationManager.annotations.collect { items ->
                cachedItems = items
                removeCallbacks(tickRunnable)
                invalidate()
            }
        }
        if (cachedItems.isNotEmpty()) {
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        cancelObservers()
        cachedItems = emptyList()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val snapshot = cachedItems
        if (snapshot.isEmpty() || width <= 0 || height <= 0) {
            return
        }

        val nowMs = System.currentTimeMillis()
        var hasActive = false
        var needsFadeFrame = false
        var earliestFadeStartMs = Long.MAX_VALUE

        for (item in snapshot) {
            val alphaFactor = AnnotationManager.computeAlphaFactor(
                item = item,
                nowMs = nowMs,
                fadeDurationMs = AnnotationManager.FADE_OUT_MS
            )
            if (alphaFactor <= 0f) continue

            hasActive = true
            drawItem(canvas, item, alphaFactor)

            val totalDuration = (item.expiresAtMs - item.createdAtMs).coerceAtLeast(1L)
            val effectiveFadeMs = min(AnnotationManager.FADE_OUT_MS, totalDuration)
            val fadeStartMs = item.expiresAtMs - effectiveFadeMs
            if (nowMs >= fadeStartMs) {
                needsFadeFrame = true
            } else if (fadeStartMs < earliestFadeStartMs) {
                earliestFadeStartMs = fadeStartMs
            }
        }

        removeCallbacks(tickRunnable)
        when {
            !hasActive -> {
                if (!prunePosted) {
                    prunePosted = true
                    post(pruneRunnable)
                }
            }
            needsFadeFrame -> {
                postInvalidateOnAnimation()
            }
            earliestFadeStartMs < Long.MAX_VALUE -> {
                val delayMs = (earliestFadeStartMs - nowMs).coerceAtLeast(16L)
                postDelayed(tickRunnable, delayMs)
            }
        }
    }

    private fun drawItem(canvas: Canvas, item: AnnotationItem, alphaFactor: Float) {
        val baseColor = AnnotationManager.parseColorArgb(item.colorHex)
        val strokeWidth = item.strokeWidthPx

        when (item.type) {
            AnnotationType.CIRCLE -> drawCircle(canvas, item, baseColor, strokeWidth, alphaFactor)
            AnnotationType.RECT -> drawRect(canvas, item, baseColor, strokeWidth, alphaFactor)
            AnnotationType.ARROW -> drawArrow(canvas, item, baseColor, strokeWidth, alphaFactor)
            AnnotationType.TEXT -> drawTextOnly(canvas, item, baseColor, alphaFactor)
        }
    }

    private fun drawCircle(
        canvas: Canvas,
        item: AnnotationItem,
        baseColor: Int,
        strokeWidth: Float,
        alphaFactor: Float
    ) {
        val (cx, cy) = AnnotationManager.resolvePoint(item.x, item.y, item.normalized, width, height)
        val radius = max(
            AnnotationManager.resolveRadius(item.radius, item.normalized, width, height),
            minCircleRadiusPx
        )

        fillPaint.color = withAlpha(baseColor, 0.10f * alphaFactor)
        canvas.drawCircle(cx, cy, radius, fillPaint)

        // Soft accent glow for dark backgrounds
        strokePaint.color = withAlpha(baseColor, 0.28f * alphaFactor)
        strokePaint.strokeWidth = strokeWidth + glowExtraPx
        canvas.drawCircle(cx, cy, radius, strokePaint)

        // Dark contrast halo for light backgrounds
        strokePaint.color = withAlpha(DARK_OUTLINE_COLOR, 0.58f * alphaFactor)
        strokePaint.strokeWidth = strokeWidth + outlineExtraPx
        canvas.drawCircle(cx, cy, radius, strokePaint)

        // Crisp primary stroke
        strokePaint.color = withAlpha(baseColor, alphaFactor)
        strokePaint.strokeWidth = strokeWidth
        canvas.drawCircle(cx, cy, radius, strokePaint)

        if (item.text.isNotBlank()) {
            drawCalloutPill(
                canvas = canvas,
                text = item.text,
                anchorX = cx,
                anchorY = cy - radius - pillGap,
                centerHorizontally = true,
                placeAbove = true,
                accentColor = baseColor,
                alphaFactor = alphaFactor
            )
        }
    }

    private fun drawRect(
        canvas: Canvas,
        item: AnnotationItem,
        baseColor: Int,
        strokeWidth: Float,
        alphaFactor: Float
    ) {
        val (x1, y1) = AnnotationManager.resolvePoint(item.x, item.y, item.normalized, width, height)
        val (x2, y2) = AnnotationManager.resolvePoint(item.x2, item.y2, item.normalized, width, height)
        val left = min(x1, x2)
        val right = max(x1, x2)
        val top = min(y1, y2)
        val bottom = max(y1, y2)
        tempRect.set(left, top, right, bottom)
        val corner = min(dp(10f), min(tempRect.width(), tempRect.height()) * 0.2f).coerceAtLeast(0f)

        fillPaint.color = withAlpha(baseColor, 0.08f * alphaFactor)
        canvas.drawRoundRect(tempRect, corner, corner, fillPaint)

        strokePaint.color = withAlpha(baseColor, 0.28f * alphaFactor)
        strokePaint.strokeWidth = strokeWidth + glowExtraPx
        canvas.drawRoundRect(tempRect, corner, corner, strokePaint)

        strokePaint.color = withAlpha(DARK_OUTLINE_COLOR, 0.58f * alphaFactor)
        strokePaint.strokeWidth = strokeWidth + outlineExtraPx
        canvas.drawRoundRect(tempRect, corner, corner, strokePaint)

        strokePaint.color = withAlpha(baseColor, alphaFactor)
        strokePaint.strokeWidth = strokeWidth
        canvas.drawRoundRect(tempRect, corner, corner, strokePaint)

        if (item.text.isNotBlank()) {
            drawCalloutPill(
                canvas = canvas,
                text = item.text,
                anchorX = left,
                anchorY = top - pillGap,
                centerHorizontally = false,
                placeAbove = true,
                accentColor = baseColor,
                alphaFactor = alphaFactor
            )
        }
    }

    private fun drawArrow(
        canvas: Canvas,
        item: AnnotationItem,
        baseColor: Int,
        strokeWidth: Float,
        alphaFactor: Float
    ) {
        val (x1, y1) = AnnotationManager.resolvePoint(item.x, item.y, item.normalized, width, height)
        val (x2, y2) = AnnotationManager.resolvePoint(item.x2, item.y2, item.normalized, width, height)
        val dx = x2 - x1
        val dy = y2 - y1
        val dist = hypot(dx, dy)

        if (dist < 1f) {
            fillPaint.color = withAlpha(DARK_OUTLINE_COLOR, 0.58f * alphaFactor)
            canvas.drawCircle(x1, y1, strokeWidth + outlineExtraPx * 0.5f, fillPaint)
            fillPaint.color = withAlpha(baseColor, alphaFactor)
            canvas.drawCircle(x1, y1, strokeWidth, fillPaint)
        } else {
            val angle = atan2(dy.toDouble(), dx.toDouble())
            val headLen = min((strokeWidth * 3.8f).coerceIn(dp(14f), dp(34f)), dist * 0.65f)
            val headHalfWidth = headLen * 0.52f
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()

            // Pull shaft end slightly into the arrowhead base so rounded caps do not poke past the tip.
            val shaftEndX = x2 - cosA * (headLen * 0.72f)
            val shaftEndY = y2 - sinA * (headLen * 0.72f)

            val baseX = x2 - cosA * headLen
            val baseY = y2 - sinA * headLen
            val perpX = -sinA * headHalfWidth
            val perpY = cosA * headHalfWidth

            arrowPath.reset()
            arrowPath.moveTo(x2, y2)
            arrowPath.lineTo(baseX + perpX, baseY + perpY)
            arrowPath.lineTo(baseX - perpX, baseY - perpY)
            arrowPath.close()

            // Glow pass
            strokePaint.color = withAlpha(baseColor, 0.28f * alphaFactor)
            strokePaint.strokeWidth = strokeWidth + glowExtraPx
            canvas.drawLine(x1, y1, shaftEndX, shaftEndY, strokePaint)
            strokePaint.strokeWidth = glowExtraPx
            canvas.drawPath(arrowPath, strokePaint)

            // Dark outline pass
            strokePaint.color = withAlpha(DARK_OUTLINE_COLOR, 0.58f * alphaFactor)
            strokePaint.strokeWidth = strokeWidth + outlineExtraPx
            canvas.drawLine(x1, y1, shaftEndX, shaftEndY, strokePaint)
            strokePaint.strokeWidth = outlineExtraPx
            canvas.drawPath(arrowPath, strokePaint)

            // Crisp primary shaft + filled arrowhead
            strokePaint.color = withAlpha(baseColor, alphaFactor)
            strokePaint.strokeWidth = strokeWidth
            canvas.drawLine(x1, y1, shaftEndX, shaftEndY, strokePaint)

            fillPaint.color = withAlpha(baseColor, alphaFactor)
            canvas.drawPath(arrowPath, fillPaint)
        }

        if (item.text.isNotBlank()) {
            drawCalloutPill(
                canvas = canvas,
                text = item.text,
                anchorX = x1,
                anchorY = y1 - pillGap,
                centerHorizontally = true,
                placeAbove = true,
                accentColor = baseColor,
                alphaFactor = alphaFactor
            )
        }
    }

    private fun drawTextOnly(
        canvas: Canvas,
        item: AnnotationItem,
        baseColor: Int,
        alphaFactor: Float
    ) {
        if (item.text.isBlank()) return
        val (px, py) = AnnotationManager.resolvePoint(item.x, item.y, item.normalized, width, height)
        drawCalloutPill(
            canvas = canvas,
            text = item.text,
            anchorX = px,
            anchorY = py,
            centerHorizontally = true,
            placeAbove = false,
            accentColor = baseColor,
            alphaFactor = alphaFactor
        )
    }

    private fun drawCalloutPill(
        canvas: Canvas,
        text: String,
        anchorX: Float,
        anchorY: Float,
        centerHorizontally: Boolean,
        placeAbove: Boolean,
        accentColor: Int,
        alphaFactor: Float
    ) {
        val maxTextWidth = (width - pillPadH * 2f - screenMargin * 2f).toInt()
            .coerceAtLeast(dp(48f).toInt())
            .coerceAtLeast(1)

        val desiredWidth = text.split('\n')
            .maxOfOrNull { labelPaint.measureText(it) }
            ?: 0f
        val layoutWidth = ceil(desiredWidth.toDouble()).toInt().coerceIn(1, maxTextWidth)

        val layout = StaticLayout.Builder
            .obtain(text, 0, text.length, labelPaint, layoutWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .build()

        val pillW = layoutWidth + pillPadH * 2f
        val pillH = layout.height + pillPadV * 2f

        val rawLeft = if (centerHorizontally) anchorX - pillW * 0.5f else anchorX
        val rawTop = if (placeAbove) anchorY - pillH else anchorY - pillH * 0.5f

        val maxLeft = (width - screenMargin - pillW).coerceAtLeast(screenMargin)
        val maxTop = (height - screenMargin - pillH).coerceAtLeast(screenMargin)
        val left = rawLeft.coerceIn(screenMargin, maxLeft)
        val top = rawTop.coerceIn(screenMargin, maxTop)

        tempRect.set(left, top, left + pillW, top + pillH)

        // Outer dark translucent scrim for high legibility on any background
        fillPaint.color = withAlpha(PILL_BACKGROUND_COLOR, 0.86f * alphaFactor)
        canvas.drawRoundRect(tempRect, pillCornerRadius, pillCornerRadius, fillPaint)

        // Colored border ring matching annotation accent
        strokePaint.color = withAlpha(accentColor, 0.90f * alphaFactor)
        strokePaint.strokeWidth = pillBorderWidth
        canvas.drawRoundRect(tempRect, pillCornerRadius, pillCornerRadius, strokePaint)

        labelPaint.color = withAlpha(Color.WHITE, alphaFactor)
        canvas.save()
        canvas.translate(left + pillPadH, top + pillPadV)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun cancelObservers() {
        removeCallbacks(tickRunnable)
        removeCallbacks(pruneRunnable)
        prunePosted = false
        collectJob?.cancel()
        collectJob = null
        viewScope = null
    }

    private fun dp(value: Float): Float = value * density

    private fun withAlpha(color: Int, factor: Float): Int {
        val alpha = (Color.alpha(color) * factor.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    companion object {
        private const val DARK_OUTLINE_COLOR: Int = 0xFF000000.toInt()
        private const val PILL_BACKGROUND_COLOR: Int = 0xFF111827.toInt()
    }
}
