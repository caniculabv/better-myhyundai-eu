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
        animateWindowsTo(targetFraction = if (down) 1f else 0f, sheenOnClose = !down)
    }

    fun animateWindowsVent() {
        animateWindowsTo(targetFraction = 0.28f, sheenOnClose = false)
    }

    private fun animateWindowsTo(targetFraction: Float, sheenOnClose: Boolean) {
        if (!overlayEnabled) return
        windowAnimator?.cancel()
        sheenAnimator?.cancel()

        val startVal = when {
            targetFraction > 0.5f && windowOpenFraction > 0.85f -> 0.15f
            targetFraction == 0f && windowOpenFraction < 0.15f -> 0.45f
            else -> windowOpenFraction
        }

        windowAnimator = ValueAnimator.ofFloat(startVal, targetFraction).apply {
            duration = 900L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                windowOpenFraction = anim.animatedValue as Float
                invalidate()
            }
            start()
        }

        if (sheenOnClose) {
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
        // Facelifted 2024-2026 Tucson NX4 (1080x598) front-left & rear-left window bounds
        frontWindowPath.reset()
        frontWindowPath.moveTo(mapX(0.700f), mapY(0.252f))
        frontWindowPath.lineTo(mapX(0.728f), mapY(0.132f))
        frontWindowPath.lineTo(mapX(0.755f), mapY(0.068f))
        frontWindowPath.lineTo(mapX(0.778f), mapY(0.068f))
        frontWindowPath.lineTo(mapX(0.808f), mapY(0.250f))
        frontWindowPath.close()

        rearWindowPath.reset()
        rearWindowPath.moveTo(mapX(0.790f), mapY(0.072f))
        rearWindowPath.lineTo(mapX(0.855f), mapY(0.105f))
        rearWindowPath.lineTo(mapX(0.892f), mapY(0.155f))
        rearWindowPath.lineTo(mapX(0.896f), mapY(0.242f))
        rearWindowPath.lineTo(mapX(0.818f), mapY(0.248f))
        rearWindowPath.close()
    }

    private fun drawWindowOpening(canvas: Canvas) {
        buildWindowPaths()
        drawSingleWindowRoll(canvas, frontWindowPath, topNy = 0.068f, bottomNy = 0.252f)
        drawSingleWindowRoll(canvas, rearWindowPath, topNy = 0.072f, bottomNy = 0.248f)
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
        val bandX = mapX(0.68f + glassSheenProgress * 0.25f)
        val bandW = drawRect.width() * 0.055f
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
            canvas.drawRect(drawRect.left, mapY(0.05f), drawRect.right, mapY(0.27f), sheenPaint)
            canvas.restore()
        }
    }

    private fun drawHeadlightPulses(canvas: Canvas, intensity: Float) {
        val baseR = max(drawRect.width(), drawRect.height())

        // Driver-side Parametric Jewel DRL segments (4 angled wings)
        drawGlowPoint(canvas, 0.525f, 0.422f, baseR * 0.058f, intensity, amber = false)
        drawGlowPoint(canvas, 0.482f, 0.440f, baseR * 0.054f, intensity, amber = false)
        drawGlowPoint(canvas, 0.420f, 0.482f, baseR * 0.050f, intensity, amber = false)
        drawGlowPoint(canvas, 0.402f, 0.520f, baseR * 0.048f, intensity, amber = false)
        // Driver-side stacked LED projector pod
        drawGlowPoint(canvas, 0.492f, 0.590f, baseR * 0.088f, intensity, amber = false)

        // Far-side Parametric DRL & projector pod
        drawGlowPoint(canvas, 0.042f, 0.432f, baseR * 0.046f, intensity, amber = false)
        drawGlowPoint(canvas, 0.035f, 0.478f, baseR * 0.044f, intensity, amber = false)
        drawGlowPoint(canvas, 0.030f, 0.515f, baseR * 0.042f, intensity, amber = false)
        drawGlowPoint(canvas, 0.024f, 0.592f, baseR * 0.068f, intensity, amber = false)

        // Amber side-mirror turn signal pulse
        drawGlowPoint(canvas, 0.785f, 0.252f, baseR * 0.034f, intensity * 0.90f, amber = true)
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
