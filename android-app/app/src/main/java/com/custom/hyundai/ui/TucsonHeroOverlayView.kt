package com.custom.hyundai.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageView
import kotlin.math.max
import kotlin.math.sin

/**
 * Transparent hardware-accelerated overlay mapped 1:1 onto the bundled `tucson_nx4_grey`
 * image bounds inside [heroImageView], providing smooth side-window roll-up/down animations
 * and parametric DRL / headlight flash pulses.
 */
class TucsonHeroOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var heroImageView: ImageView? = null
    var overlayEnabled: Boolean = true
        set(value) {
            field = value
            visibility = if (value) VISIBLE else GONE
        }

    // 0.0f = windows fully closed (up), 1.0f = windows rolled down into doors
    private var windowOpenFraction: Float = 0f
    // Subtle glass sheen sweep progress (0..1) on close
    private var glassSheenProgress: Float = 0f
    // 0.0f = lights off, 1.0f = peak flash intensity
    private var lightFlashIntensity: Float = 0f

    private var windowAnimator: ValueAnimator? = null
    private var sheenAnimator: ValueAnimator? = null
    private var flashAnimator: ValueAnimator? = null

    private val drawRect = RectF()
    private val frontWindowPath = Path()
    private val rearWindowPath = Path()

    private val cabinInteriorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glassEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(190, 210, 232, 255)
    }
    private val glassTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(64, 150, 195, 235)
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val lightGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun setWindowsOpenImmediate(open: Boolean) {
        windowAnimator?.cancel()
        windowOpenFraction = if (open) 1f else 0f
        invalidate()
    }

    fun animateWindowsRoll(down: Boolean) {
        if (!overlayEnabled) return
        windowAnimator?.cancel()
        sheenAnimator?.cancel()

        val startVal = when {
            down && windowOpenFraction > 0.85f -> 0.15f
            !down && windowOpenFraction < 0.15f -> 0.45f
            else -> windowOpenFraction
        }
        val endVal = if (down) 1f else 0f

        windowAnimator = ValueAnimator.ofFloat(startVal, endVal).apply {
            duration = 900L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                windowOpenFraction = anim.animatedValue as Float
                invalidate()
            }
            start()
        }

        if (!down) {
            sheenAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = 520L
                duration = 500L
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { anim ->
                    glassSheenProgress = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            glassSheenProgress = 0f
        }
    }

    fun animateFlashLights() {
        if (!overlayEnabled) return
        flashAnimator?.cancel()
        flashAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1450L
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                // Three crisp automotive blink pulses
                val cycle = (t * 3f) % 1f
                val envelope = when {
                    cycle < 0.28f -> sin((cycle / 0.28f) * Math.PI).toFloat()
                    cycle < 0.56f -> sin(((cycle - 0.28f) / 0.28f) * Math.PI).toFloat() * 0.55f
                    else -> 0f
                }
                lightFlashIntensity = envelope.coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        windowAnimator?.cancel()
        sheenAnimator?.cancel()
        flashAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!overlayEnabled) return
        if (!computeHeroImageRect()) return

        if (windowOpenFraction > 0.005f) {
            drawWindowOpening(canvas)
        }
        if (glassSheenProgress in 0.01f..0.99f) {
            drawClosingSheen(canvas)
        }
        if (lightFlashIntensity > 0.01f) {
            drawHeadlightPulses(canvas, lightFlashIntensity)
        }
    }

    private fun computeHeroImageRect(): Boolean {
        val iv = heroImageView ?: return false
        val drawable = iv.drawable ?: return false
        val iw = drawable.intrinsicWidth.toFloat()
        val ih = drawable.intrinsicHeight.toFloat()
        if (iw <= 0f || ih <= 0f) return false

        val availW = (iv.width - iv.paddingLeft - iv.paddingRight).toFloat()
        val availH = (iv.height - iv.paddingTop - iv.paddingBottom).toFloat()
        if (availW <= 0f || availH <= 0f) return false

        val imgRatio = iw / ih
        val viewRatio = availW / availH
        val drawW: Float
        val drawH: Float
        if (viewRatio > imgRatio) {
            drawH = availH
            drawW = drawH * imgRatio
        } else {
            drawW = availW
            drawH = drawW / imgRatio
        }
        val offsetX = (iv.left - left) + iv.paddingLeft + (availW - drawW) / 2f
        val offsetY = (iv.top - top) + iv.paddingTop + (availH - drawH) / 2f
        drawRect.set(offsetX, offsetY, offsetX + drawW, offsetY + drawH)
        return true
    }

    private fun mapX(nx: Float): Float = drawRect.left + nx * drawRect.width()
    private fun mapY(ny: Float): Float = drawRect.top + ny * drawRect.height()

    private fun buildWindowPaths() {
        frontWindowPath.reset()
        frontWindowPath.moveTo(mapX(0.580f), mapY(0.278f))
        frontWindowPath.lineTo(mapX(0.600f), mapY(0.165f))
        frontWindowPath.lineTo(mapX(0.646f), mapY(0.064f))
        frontWindowPath.lineTo(mapX(0.718f), mapY(0.056f))
        frontWindowPath.lineTo(mapX(0.734f), mapY(0.268f))
        frontWindowPath.close()

        rearWindowPath.reset()
        rearWindowPath.moveTo(mapX(0.749f), mapY(0.064f))
        rearWindowPath.lineTo(mapX(0.822f), mapY(0.084f))
        rearWindowPath.lineTo(mapX(0.868f), mapY(0.148f))
        rearWindowPath.lineTo(mapX(0.866f), mapY(0.242f))
        rearWindowPath.lineTo(mapX(0.753f), mapY(0.265f))
        rearWindowPath.close()
    }

    private fun drawWindowOpening(canvas: Canvas) {
        buildWindowPaths()
        drawSingleWindowRoll(canvas, frontWindowPath, topNy = 0.056f, bottomNy = 0.278f)
        drawSingleWindowRoll(canvas, rearWindowPath, topNy = 0.064f, bottomNy = 0.265f)
    }

    private fun drawSingleWindowRoll(
        canvas: Canvas,
        clipPath: Path,
        topNy: Float,
        bottomNy: Float,
    ) {
        val topY = mapY(topNy)
        val bottomY = mapY(bottomNy)
        val glassTopY = topY + (bottomY - topY) * windowOpenFraction

        canvas.save()
        canvas.clipPath(clipPath)

        // Deep dark cabin opening above the sliding glass edge
        cabinInteriorPaint.shader = LinearGradient(
            0f, topY, 0f, glassTopY + 6f,
            intArrayOf(
                Color.argb(232, 8, 11, 16),
                Color.argb(205, 16, 22, 30),
            ),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(drawRect.left, topY, drawRect.right, glassTopY, cabinInteriorPaint)

        // Remaining visible window glass pane + crisp sliding top rim
        if (windowOpenFraction < 0.98f) {
            canvas.drawRect(drawRect.left, glassTopY, drawRect.right, bottomY, glassTintPaint)
            canvas.drawLine(drawRect.left, glassTopY, drawRect.right, glassTopY, glassEdgePaint)
        }
        canvas.restore()
    }

    private fun drawClosingSheen(canvas: Canvas) {
        buildWindowPaths()
        val bandX = mapX(0.56f + glassSheenProgress * 0.34f)
        val bandW = drawRect.width() * 0.06f
        sheenPaint.shader = LinearGradient(
            bandX - bandW, 0f, bandX + bandW, 0f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(120, 220, 240, 255),
                Color.TRANSPARENT,
            ),
            null,
            Shader.TileMode.CLAMP,
        )

        for (path in listOf(frontWindowPath, rearWindowPath)) {
            canvas.save()
            canvas.clipPath(path)
            canvas.drawRect(drawRect.left, mapY(0.04f), drawRect.right, mapY(0.29f), sheenPaint)
            canvas.restore()
        }
    }

    private fun drawHeadlightPulses(canvas: Canvas, intensity: Float) {
        val baseR = max(drawRect.width(), drawRect.height())

        // Right-side Parametric DRL wings (closest to viewer)
        drawGlowPoint(canvas, 0.258f, 0.454f, baseR * 0.065f, intensity, amber = false)
        drawGlowPoint(canvas, 0.214f, 0.494f, baseR * 0.060f, intensity, amber = false)
        drawGlowPoint(canvas, 0.180f, 0.548f, baseR * 0.055f, intensity, amber = false)
        // Right-side main projector headlight
        drawGlowPoint(canvas, 0.295f, 0.622f, baseR * 0.095f, intensity, amber = false)

        // Far-side DRL & projector headlight
        drawGlowPoint(canvas, 0.036f, 0.486f, baseR * 0.052f, intensity, amber = false)
        drawGlowPoint(canvas, 0.025f, 0.538f, baseR * 0.050f, intensity, amber = false)
        drawGlowPoint(canvas, 0.020f, 0.608f, baseR * 0.072f, intensity, amber = false)

        // Subtle amber mirror turn signal pulse
        drawGlowPoint(canvas, 0.625f, 0.252f, baseR * 0.034f, intensity * 0.85f, amber = true)
    }

    private fun drawGlowPoint(
        canvas: Canvas,
        nx: Float,
        ny: Float,
        radius: Float,
        intensity: Float,
        amber: Boolean,
    ) {
        val cx = mapX(nx)
        val cy = mapY(ny)
        val coreAlpha = (240 * intensity).toInt().coerceIn(0, 255)
        val midAlpha = (155 * intensity).toInt().coerceIn(0, 255)

        val coreColor = if (amber) {
            Color.argb(coreAlpha, 255, 210, 120)
        } else {
            Color.argb(coreAlpha, 238, 248, 255)
        }
        val midColor = if (amber) {
            Color.argb(midAlpha, 245, 166, 35)
        } else {
            Color.argb(midAlpha, 116, 192, 252)
        }

        lightGlowPaint.shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(coreColor, midColor, Color.TRANSPARENT),
            floatArrayOf(0f, 0.38f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, radius, lightGlowPaint)
    }
}
