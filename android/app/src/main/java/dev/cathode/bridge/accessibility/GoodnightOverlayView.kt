package dev.cathode.bridge.accessibility

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * OLED-friendly full-screen Goodnight Cartographer overlay view.
 *
 * Uses a pure black (#000000) canvas with a calm, low-luminance animated Cathode constellation
 * compass, live step status, smooth progress bar, and cancel hint so nightly maintenance hides
 * underlying app switches without glaring in a dark room.
 */
class GoodnightOverlayView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private var titleText: String = DEFAULT_TITLE
    private var statusText: String = DEFAULT_STATUS
    private var hintText: String = DEFAULT_HINT
    private var stepIndex: Int = 0
    private var totalSteps: Int = 0

    private var displayedProgress: Float = 0f
    private var targetProgress: Float = 0f
    private var sweepPhase: Float = 0f
    private var pulsePhase: Float = 0f

    private var sweepAnimator: ValueAnimator? = null
    private var progressAnimator: ValueAnimator? = null

    private val bgPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val starfieldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C7D4F5")
        style = Paint.Style.FILL
    }

    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A3554")
        style = Paint.Style.STROKE
        strokeWidth = dp(1.25f)
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(7f)), 0f)
    }

    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1D2640")
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }

    private val sweepArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
    }

    private val constellationLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7AA2F7")
        alpha = 150
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        strokeCap = Paint.Cap.ROUND
    }

    private val tetherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E8B86D")
        alpha = 110
        style = Paint.Style.STROKE
        strokeWidth = dp(1.1f)
    }

    private val starPendingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#39486E")
        style = Paint.Style.FILL
    }

    private val starDonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A9C4FF")
        style = Paint.Style.FILL
    }

    private val starActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5CB86")
        style = Paint.Style.FILL
    }

    private val starActiveHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E8B86D")
        style = Paint.Style.FILL
    }

    private val centerCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F2EFE9")
        style = Paint.Style.FILL
    }

    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F2EFE9")
        textSize = dp(26f)
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        letterSpacing = 0.08f
        textAlign = Paint.Align.CENTER
    }

    private val statusPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9AA8C7")
        textSize = dp(14.5f)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val stepCountPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6E7D9E")
        textSize = dp(12f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.1f
        textAlign = Paint.Align.CENTER
    }

    private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4D5870")
        textSize = dp(12f)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val barTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#182035")
        style = Paint.Style.FILL
    }

    private val barFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val compassBounds = RectF()
    private val barTrackRect = RectF()
    private val barFillRect = RectF()

    // Deterministic low-luminance night-sky stars (normalized coordinates, radius dp, phase offset).
    private data class SkyStar(val nx: Float, val ny: Float, val rDp: Float, val phase: Float)

    private val skyStars: List<SkyStar> = listOf(
        SkyStar(0.11f, 0.18f, 1.1f, 0.2f), SkyStar(0.22f, 0.12f, 0.9f, 1.4f),
        SkyStar(0.31f, 0.25f, 1.2f, 2.7f), SkyStar(0.16f, 0.42f, 1.0f, 3.8f),
        SkyStar(0.08f, 0.67f, 1.3f, 0.9f), SkyStar(0.19f, 0.79f, 0.9f, 4.5f),
        SkyStar(0.28f, 0.86f, 1.1f, 2.1f), SkyStar(0.39f, 0.15f, 0.8f, 5.2f),
        SkyStar(0.62f, 0.14f, 1.0f, 1.8f), SkyStar(0.73f, 0.23f, 1.3f, 3.1f),
        SkyStar(0.84f, 0.17f, 0.9f, 0.6f), SkyStar(0.91f, 0.34f, 1.1f, 4.0f),
        SkyStar(0.86f, 0.56f, 1.2f, 2.4f), SkyStar(0.92f, 0.74f, 0.9f, 5.6f),
        SkyStar(0.78f, 0.83f, 1.1f, 1.1f), SkyStar(0.67f, 0.88f, 0.8f, 3.5f),
        SkyStar(0.14f, 0.29f, 0.8f, 4.9f), SkyStar(0.81f, 0.39f, 0.9f, 0.4f),
        SkyStar(0.25f, 0.61f, 0.8f, 2.9f), SkyStar(0.74f, 0.65f, 1.0f, 4.2f),
    )

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun applyState(
        title: String,
        status: String,
        step: Int,
        total: Int,
        progress: Float,
        hint: String,
    ) {
        titleText = title
        statusText = status
        stepIndex = step.coerceAtLeast(0)
        totalSteps = total.coerceAtLeast(0)
        hintText = hint

        val clamped = progress.coerceIn(0f, 1f)
        if (clamped != targetProgress) {
            targetProgress = clamped
            animateProgressTo(clamped)
        }
        invalidate()
    }

    fun startAnimations() {
        if (sweepAnimator?.isRunning == true) return
        sweepAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 7_500L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                sweepPhase = v * 360f
                pulsePhase = v * (2.0 * PI).toFloat()
                invalidate()
            }
            start()
        }
    }

    fun stopAnimations() {
        sweepAnimator?.cancel()
        sweepAnimator = null
        progressAnimator?.cancel()
        progressAnimator = null
    }

    private fun animateProgressTo(target: Float) {
        progressAnimator?.cancel()
        val start = displayedProgress
        if (kotlin.math.abs(target - start) < 0.005f) {
            displayedProgress = target
            invalidate()
            return
        }
        progressAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = 420L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                displayedProgress = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val cx = w * 0.5f
        val compassCy = h * 0.39f
        val auraRadius = min(w, h) * 0.34f
        auraPaint.shader = RadialGradient(
            cx,
            compassCy,
            auraRadius,
            intArrayOf(
                Color.parseColor("#18213D"),
                Color.parseColor("#0A0E1C"),
                Color.BLACK,
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )

        sweepArcPaint.shader = SweepGradient(
            cx,
            compassCy,
            intArrayOf(
                Color.TRANSPARENT,
                Color.parseColor("#007AA2F7"),
                Color.parseColor("#667AA2F7"),
                Color.parseColor("#DCE8B86D"),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.58f, 0.82f, 0.96f, 1f),
        )

        val barWidth = min(w * 0.34f, dp(320f))
        val barLeft = cx - barWidth * 0.5f
        val barRight = cx + barWidth * 0.5f
        val barTop = h * 0.675f
        val barHeight = dp(3.5f)
        barTrackRect.set(barLeft, barTop, barRight, barTop + barHeight)

        barFillPaint.shader = LinearGradient(
            barLeft,
            barTop,
            barRight,
            barTop,
            Color.parseColor("#7AA2F7"),
            Color.parseColor("#F5CB86"),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimations()
    }

    override fun onDetachedFromWindow() {
        stopAnimations()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Pure OLED black backdrop + soft low-glare radial midnight aura.
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val cx = w * 0.5f
        val compassCy = h * 0.39f
        canvas.drawCircle(cx, compassCy, min(w, h) * 0.34f, auraPaint)

        // Subtle twinkling night-sky stars.
        for (star in skyStars) {
            val twinkle = 0.5f + 0.5f * sin(pulsePhase * 1.5f + star.phase)
            starfieldPaint.alpha = (14 + twinkle * 38).toInt()
            canvas.drawCircle(star.nx * w, star.ny * h, dp(star.rDp), starfieldPaint)
        }

        // Compass geometry.
        val outerR = min(w, h) * 0.135f
        val innerR = outerR * 0.58f
        compassBounds.set(cx - outerR, compassCy - outerR, cx + outerR, compassCy + outerR)

        // Slowly rotating dashed outer ring & calm inner ring.
        canvas.save()
        canvas.rotate(sweepPhase * 0.18f, cx, compassCy)
        canvas.drawCircle(cx, compassCy, outerR, outerRingPaint)
        canvas.restore()

        canvas.drawCircle(cx, compassCy, innerR, innerRingPaint)

        // Rotating phosphor sweep arc.
        canvas.save()
        canvas.rotate(sweepPhase, cx, compassCy)
        canvas.drawOval(compassBounds, sweepArcPaint)
        canvas.restore()

        // Orbital constellation star nodes (one per step, or 6 ambient nodes when total == 0).
        val nodeCount = if (totalSteps > 0) totalSteps.coerceIn(1, 12) else 6
        val completedCount = if (totalSteps > 0) {
            if (displayedProgress >= 0.995f) nodeCount else (stepIndex - 1).coerceIn(0, nodeCount)
        } else {
            0
        }
        val activeIdx = if (totalSteps > 0 && stepIndex in 1..nodeCount && displayedProgress < 0.995f) {
            stepIndex - 1
        } else {
            -1
        }

        var prevX = 0f
        var prevY = 0f
        for (i in 0 until nodeCount) {
            val angle = (-PI / 2.0) + (2.0 * PI * i / nodeCount)
            val radialJitter = if (i % 2 == 0) outerR else outerR * 0.84f
            val sx = cx + (cos(angle) * radialJitter).toFloat()
            val sy = compassCy + (sin(angle) * radialJitter).toFloat()

            // Draw faint constellation tether between completed nodes.
            if (i > 0 && i <= completedCount) {
                canvas.drawLine(prevX, prevY, sx, sy, constellationLinePaint)
            }
            if (i == activeIdx) {
                // Soft beam from compass center to the currently active step node.
                canvas.drawLine(cx, compassCy, sx, sy, tetherPaint)
                val pulse = 0.5f + 0.5f * sin(pulsePhase * 3f)
                starActiveHaloPaint.alpha = (36 + pulse * 54).toInt()
                canvas.drawCircle(sx, sy, dp(7f + pulse * 4f), starActiveHaloPaint)
                canvas.drawCircle(sx, sy, dp(3.4f), starActivePaint)
            } else if (i < completedCount) {
                canvas.drawCircle(sx, sy, dp(2.8f), starDonePaint)
            } else {
                canvas.drawCircle(sx, sy, dp(2.1f), starPendingPaint)
            }
            prevX = sx
            prevY = sy
        }

        // Center Cathode 4-point star glyph.
        drawFourPointStar(canvas, cx, compassCy, dp(8.5f), dp(2.4f), centerCorePaint)

        // Title & live status typography.
        val maxTextWidth = w * 0.72f
        val titleY = h * 0.595f
        val clippedTitle = TextUtils.ellipsize(titleText, titlePaint, maxTextWidth, TextUtils.TruncateAt.END).toString()
        canvas.drawText(clippedTitle, cx, titleY, titlePaint)

        val statusY = titleY + dp(26f)
        val clippedStatus = TextUtils.ellipsize(statusText, statusPaint, maxTextWidth, TextUtils.TruncateAt.END).toString()
        canvas.drawText(clippedStatus, cx, statusY, statusPaint)

        // Sleek progress bar.
        val barRadius = barTrackRect.height() * 0.5f
        canvas.drawRoundRect(barTrackRect, barRadius, barRadius, barTrackPaint)

        val effectiveProgress = if (totalSteps > 0) {
            displayedProgress.coerceIn(0.04f, 1f)
        } else {
            // Indeterminate gentle glide when total is unknown.
            val slide = (sweepPhase % 360f) / 360f
            val segW = barTrackRect.width() * 0.28f
            val left = barTrackRect.left + slide * (barTrackRect.width() - segW)
            barFillRect.set(left, barTrackRect.top, left + segW, barTrackRect.bottom)
            canvas.drawRoundRect(barFillRect, barRadius, barRadius, barFillPaint)
            -1f
        }
        if (effectiveProgress >= 0f) {
            val fillRight = barTrackRect.left + barTrackRect.width() * effectiveProgress
            barFillRect.set(barTrackRect.left, barTrackRect.top, fillRight, barTrackRect.bottom)
            canvas.drawRoundRect(barFillRect, barRadius, barRadius, barFillPaint)
        }

        // Step counter (e.g., "2 / 6").
        if (totalSteps > 0 && stepIndex > 0) {
            val stepText = "${stepIndex.coerceAtMost(totalSteps)} / $totalSteps"
            canvas.drawText(stepText, cx, barTrackRect.bottom + dp(22f), stepCountPaint)
        }

        // Quiet cancel hint near the bottom.
        if (hintText.isNotEmpty()) {
            val clippedHint = TextUtils.ellipsize(hintText, hintPaint, maxTextWidth, TextUtils.TruncateAt.END).toString()
            canvas.drawText(clippedHint, cx, h * 0.89f, hintPaint)
        }
    }

    private fun drawFourPointStar(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        outerR: Float,
        innerR: Float,
        paint: Paint,
    ) {
        val path = android.graphics.Path()
        for (i in 0 until 8) {
            val r = if (i % 2 == 0) outerR else innerR
            val angle = (-PI / 2.0) + (i * PI / 4.0)
            val px = cx + (cos(angle) * r).toFloat()
            val py = cy + (sin(angle) * r).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        canvas.drawPath(path, paint)
    }

    companion object {
        const val DEFAULT_TITLE = "Goodnight"
        const val DEFAULT_STATUS = "Preparing nightly check…"
        const val DEFAULT_HINT = "Press any remote button to cancel"
    }
}
