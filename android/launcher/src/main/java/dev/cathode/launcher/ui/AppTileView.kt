package dev.cathode.launcher.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import dev.cathode.launcher.R
import dev.cathode.launcher.model.AppTileModel
import kotlin.math.min

class AppTileView(
    context: Context,
    val style: Style,
) : View(context) {

    enum class Style {
        HERO,
        COMPACT,
    }

    private val density = resources.displayMetrics.density
    private val cornerRadius = if (style == Style.HERO) 14f * density else 11f * density
    private val iconCornerRadius = if (style == Style.HERO) 14f * density else 10f * density
    private val strokeInset = 1.5f * density
    private val focusStrokeWidth = 2.5f * density
    private val innerStrokeWidth = 1f * density
    private val hairlineStrokeWidth = 1f * density
    private val badgeText = context.getString(R.string.badge_install)
    private val installSuffix = context.getString(R.string.cd_install_suffix)

    private val cardRect = RectF()
    private val focusRect = RectF()
    private val innerFocusRect = RectF()
    private val iconRect = RectF()
    private val badgeRect = RectF()
    private val cardClipPath = Path()
    private val iconClipPath = Path()
    private val playPath = Path()
    private val bitmapSrcRect = Rect()
    private val bitmapDstRect = Rect()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
    }
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
    }
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeWidth = hairlineStrokeWidth
        color = COLOR_BORDER_IDLE
    }
    private val dashedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }
    private val focusRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeWidth = focusStrokeWidth
        color = COLOR_FOCUS_RING
    }
    private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeWidth = innerStrokeWidth
        color = COLOR_FOCUS_INNER
    }
    private val placeholderCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
    }
    private val placeholderGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = COLOR_BG_BASE
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = COLOR_BADGE_BG
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_TITLE
        textSize = (if (this@AppTileView.style == Style.HERO) 16f else 11.5f) * this@AppTileView.density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_BADGE_TEXT
        textSize = 11.5f * this@AppTileView.density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private var model: AppTileModel? = null
    private var ellipsizedTitle: String = ""
    private var measuredTitleWidth: Float = 0f
    private var accessibleLabel: String = ""
    private var accentWashColor: Int = 0
    private var dashedColor: Int = 0
    private var badgeCenterY: Float = 0f
    private var badgeTextBaseline: Float = 0f
    private var badgeTextX: Float = 0f

    var onLaunch: ((AppTileModel) -> Unit)? = null
    var onTogglePin: ((AppTileModel) -> Unit)? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        isLongClickable = true
        setWillNotDraw(false)
        setOnClickListener {
            val current = model ?: return@setOnClickListener
            onLaunch?.invoke(current)
        }
        setOnLongClickListener {
            val current = model ?: return@setOnLongClickListener false
            onTogglePin?.invoke(current)
            true
        }
    }

    fun bind(newModel: AppTileModel) {
        model = newModel
        val item = newModel.item
        accessibleLabel = if (item.isInstalled) {
            item.label
        } else {
            "${item.label} ($installSuffix)"
        }
        contentDescription = accessibleLabel

        val r = (newModel.accentColor ushr 16) and 0xFF
        val g = (newModel.accentColor ushr 8) and 0xFF
        val b = newModel.accentColor and 0xFF
        accentWashColor = (0x2A shl 24) or (r shl 16) or (g shl 8) or b
        dashedColor = (0x80 shl 24) or (r shl 16) or (g shl 8) or b

        if (width > 0 && height > 0) {
            updateGeometry(width, height)
        }
        invalidate()
    }

    fun boundPackageName(): String? = model?.item?.packageName

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.text = accessibleLabel
        info.contentDescription = accessibleLabel
        info.isClickable = true
        info.isFocusable = true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            val current = model ?: return false
            onTogglePin?.invoke(current)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGeometry(w, h)
    }

    private fun updateGeometry(w: Int, h: Int) {
        val inset = strokeInset + focusStrokeWidth * 0.5f
        cardRect.set(inset, inset, w - inset, h - inset)
        focusRect.set(
            focusStrokeWidth * 0.5f,
            focusStrokeWidth * 0.5f,
            w - focusStrokeWidth * 0.5f,
            h - focusStrokeWidth * 0.5f,
        )
        val innerInset = inset + innerStrokeWidth * 0.5f
        innerFocusRect.set(innerInset, innerInset, w - innerInset, h - innerInset)

        cardClipPath.reset()
        cardClipPath.addRoundRect(cardRect, cornerRadius, cornerRadius, Path.Direction.CW)

        val scrimTop = cardRect.bottom - cardRect.height() * 0.56f
        scrimPaint.shader = LinearGradient(
            0f,
            scrimTop,
            0f,
            cardRect.bottom,
            0x00090B10,
            0xD9090B10.toInt(),
            Shader.TileMode.CLAMP,
        )

        val current = model
        val horizontalPad = if (style == Style.HERO) 14f * density else 8f * density
        val maxTitleWidth = (cardRect.width() - horizontalPad * 2f).coerceAtLeast(0f)
        val rawTitle = current?.item?.label ?: ""
        ellipsizedTitle = TextUtils.ellipsize(
            rawTitle,
            titlePaint,
            maxTitleWidth,
            TextUtils.TruncateAt.END,
        ).toString()
        measuredTitleWidth = titlePaint.measureText(ellipsizedTitle)

        if (current?.isWideBanner == true && current.artwork != null) {
            val bmp = current.artwork
            bitmapSrcRect.set(0, 0, bmp.width, bmp.height)
            bitmapDstRect.set(
                cardRect.left.toInt(),
                cardRect.top.toInt(),
                cardRect.right.toInt(),
                cardRect.bottom.toInt(),
            )
        } else {
            val iconSize = if (style == Style.HERO) {
                if (current?.item?.isInstalled == false) 52f * density else 60f * density
            } else {
                34f * density
            }
            val iconLeft = cardRect.centerX() - iconSize * 0.5f
            val iconTop = if (style == Style.HERO) {
                if (current?.item?.isInstalled == false) {
                    cardRect.top + 22f * density
                } else {
                    cardRect.top + 28f * density
                }
            } else {
                cardRect.top + 10f * density
            }
            iconRect.set(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
            iconClipPath.reset()
            iconClipPath.addRoundRect(iconRect, iconCornerRadius, iconCornerRadius, Path.Direction.CW)

            val cx = iconRect.centerX()
            val cy = iconRect.centerY()
            val tri = iconSize * 0.22f
            playPath.reset()
            playPath.moveTo(cx - tri * 0.65f, cy - tri)
            playPath.lineTo(cx + tri * 1.1f, cy)
            playPath.lineTo(cx - tri * 0.65f, cy + tri)
            playPath.close()

            if (current?.artwork != null) {
                bitmapSrcRect.set(0, 0, current.artwork.width, current.artwork.height)
                bitmapDstRect.set(
                    iconRect.left.toInt(),
                    iconRect.top.toInt(),
                    iconRect.right.toInt(),
                    iconRect.bottom.toInt(),
                )
            }
        }

        val badgeWidth = badgeTextPaint.measureText(badgeText) + 18f * density
        val badgeHeight = 22f * density
        val badgeLeft = cardRect.centerX() - badgeWidth * 0.5f
        val badgeTop = cardRect.bottom - 30f * density
        badgeRect.set(badgeLeft, badgeTop, badgeLeft + badgeWidth, badgeTop + badgeHeight)
        badgeCenterY = badgeRect.centerY()
        val badgeFm = badgeTextPaint.fontMetrics
        badgeTextBaseline = badgeCenterY - (badgeFm.ascent + badgeFm.descent) * 0.5f
        badgeTextX = badgeRect.centerX() - badgeTextPaint.measureText(badgeText) * 0.5f
    }

    override fun onDraw(canvas: Canvas) {
        val current = model ?: return
        val focused = isFocused

        bgPaint.color = if (focused) COLOR_BG_FOCUSED else COLOR_BG_IDLE
        canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, bgPaint)

        if (current.isWideBanner && current.artwork != null) {
            val saveCount = canvas.save()
            canvas.clipPath(cardClipPath)
            canvas.drawBitmap(current.artwork, bitmapSrcRect, bitmapDstRect, bitmapPaint)
            canvas.drawRect(cardRect, scrimPaint)
            val tx = cardRect.left + (if (style == Style.HERO) 14f else 8f) * density
            val fm = titlePaint.fontMetrics
            val ty = cardRect.bottom - (if (style == Style.HERO) 12f else 6f) * density - fm.descent
            canvas.drawText(ellipsizedTitle, tx, ty, titlePaint)
            canvas.restoreToCount(saveCount)
        } else {
            val saveCount = canvas.save()
            canvas.clipPath(cardClipPath)
            tintPaint.color = accentWashColor
            canvas.drawRect(cardRect, tintPaint)
            canvas.restoreToCount(saveCount)

            if (current.item.isInstalled && current.artwork != null) {
                val iconSave = canvas.save()
                canvas.clipPath(iconClipPath)
                canvas.drawBitmap(current.artwork, bitmapSrcRect, bitmapDstRect, bitmapPaint)
                canvas.restoreToCount(iconSave)
            } else {
                placeholderCirclePaint.color = current.accentColor
                canvas.drawCircle(
                    iconRect.centerX(),
                    iconRect.centerY(),
                    min(iconRect.width(), iconRect.height()) * 0.5f,
                    placeholderCirclePaint,
                )
                canvas.drawPath(playPath, placeholderGlyphPaint)
            }

            val tx = cardRect.centerX() - measuredTitleWidth * 0.5f
            val fm = titlePaint.fontMetrics
            val ty = if (!current.item.isInstalled && style == Style.HERO) {
                iconRect.bottom + 10f * density - fm.ascent
            } else {
                val bottomPad = if (style == Style.HERO) 18f * density else 10f * density
                cardRect.bottom - bottomPad - fm.descent
            }
            canvas.drawText(ellipsizedTitle, tx, ty, titlePaint)

            if (!current.item.isInstalled && style == Style.HERO) {
                canvas.drawRoundRect(badgeRect, badgeRect.height() * 0.5f, badgeRect.height() * 0.5f, badgeBgPaint)
                canvas.drawText(badgeText, badgeTextX, badgeTextBaseline, badgeTextPaint)
            }
        }

        if (focused) {
            canvas.drawRoundRect(innerFocusRect, cornerRadius, cornerRadius, innerRingPaint)
            canvas.drawRoundRect(focusRect, cornerRadius + focusStrokeWidth * 0.5f, cornerRadius + focusStrokeWidth * 0.5f, focusRingPaint)
        } else if (!current.item.isInstalled) {
            dashedBorderPaint.color = dashedColor
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, dashedBorderPaint)
        } else {
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, borderPaint)
        }
    }

    companion object {
        private const val COLOR_BG_BASE = 0xFF090B10.toInt()
        private const val COLOR_BG_IDLE = 0xFF141821.toInt()
        private const val COLOR_BG_FOCUSED = 0xFF1C2333.toInt()
        private const val COLOR_BORDER_IDLE = 0x22FFFFFF
        private const val COLOR_FOCUS_RING = 0xFFFFFFFF.toInt()
        private const val COLOR_FOCUS_INNER = 0x55FFFFFF
        private const val COLOR_TITLE = 0xFFF8FAFC.toInt()
        private const val COLOR_BADGE_BG = 0x331DB954
        private const val COLOR_BADGE_TEXT = 0xFF86EFAC.toInt()
    }
}
