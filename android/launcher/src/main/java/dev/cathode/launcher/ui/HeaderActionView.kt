package dev.cathode.launcher.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class HeaderActionView(
    context: Context,
    private val label: String,
) : View(context) {

    private val density = resources.displayMetrics.density
    private val pillRect = RectF()
    private val focusRect = RectF()
    private val focusStroke = 2f * density
    private val borderStroke = 1f * density
    private val gearRadius = 5.5f * density
    private val gearInnerRadius = 2.4f * density
    private val horizontalPad = 14f * density
    private val iconGap = 8f * density
    private val iconSize = 16f * density
    private val desiredHeight = 36f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = borderStroke
        color = COLOR_BORDER_IDLE
    }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = focusStroke
        color = COLOR_FOCUS
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        color = COLOR_TEXT
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_TEXT
        textSize = 14f * density
        typeface = MEDIUM_TYPEFACE
    }

    private val gearToothLines = FloatArray(8 * 4)
    private var textBaseline = 0f
    private var iconCenterX = 0f
    private var iconCenterY = 0f
    private var textX = 0f

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        contentDescription = label
        setWillNotDraw(false)
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.text = label
        info.contentDescription = label
        info.isClickable = true
        info.isFocusable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val textW = textPaint.measureText(label)
        val w = (horizontalPad * 2f + iconSize + iconGap + textW + focusStroke * 2f).roundToInt()
        val h = (desiredHeight + focusStroke * 2f).roundToInt()
        setMeasuredDimension(
            resolveSize(w, widthMeasureSpec),
            resolveSize(h, heightMeasureSpec),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val halfFocus = focusStroke * 0.5f
        focusRect.set(halfFocus, halfFocus, w - halfFocus, h - halfFocus)
        val pillInset = focusStroke + 1f * density
        pillRect.set(pillInset, pillInset, w - pillInset, h - pillInset)
        iconCenterX = pillRect.left + horizontalPad + iconSize * 0.5f
        iconCenterY = pillRect.centerY()
        textX = iconCenterX + iconSize * 0.5f + iconGap
        val fm = textPaint.fontMetrics
        textBaseline = pillRect.centerY() - (fm.ascent + fm.descent) * 0.5f
        val innerTooth = gearRadius - 0.8f * density
        val outerTooth = gearRadius + 2.1f * density
        for (i in 0 until 8) {
            val angle = i * (PI / 4.0)
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            val base = i * 4
            gearToothLines[base] = iconCenterX + cosA * innerTooth
            gearToothLines[base + 1] = iconCenterY + sinA * innerTooth
            gearToothLines[base + 2] = iconCenterX + cosA * outerTooth
            gearToothLines[base + 3] = iconCenterY + sinA * outerTooth
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val focused = isFocused
        val radius = pillRect.height() * 0.5f
        bgPaint.color = if (focused) COLOR_BG_FOCUSED else COLOR_BG_IDLE
        canvas.drawRoundRect(pillRect, radius, radius, bgPaint)

        canvas.drawLines(gearToothLines, iconStrokePaint)
        canvas.drawCircle(iconCenterX, iconCenterY, gearRadius - 1.2f * density, iconStrokePaint)
        canvas.drawCircle(iconCenterX, iconCenterY, gearInnerRadius, bgPaint)

        canvas.drawText(label, textX, textBaseline, textPaint)

        if (focused) {
            canvas.drawRoundRect(focusRect, focusRect.height() * 0.5f, focusRect.height() * 0.5f, focusPaint)
        } else {
            canvas.drawRoundRect(pillRect, radius, radius, borderPaint)
        }
    }

    companion object {
        private val MEDIUM_TYPEFACE: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private const val COLOR_BG_IDLE = 0xFF141821.toInt()
        private const val COLOR_BG_FOCUSED = 0xFF1C2333.toInt()
        private const val COLOR_BORDER_IDLE = 0x26FFFFFF
        private const val COLOR_FOCUS = 0xFFFFFFFF.toInt()
        private const val COLOR_TEXT = 0xFFF1F5F9.toInt()
    }
}
