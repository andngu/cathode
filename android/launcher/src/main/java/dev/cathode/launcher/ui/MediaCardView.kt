package dev.cathode.launcher.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import dev.cathode.launcher.R
import dev.cathode.launcher.model.CardFormatter
import dev.cathode.launcher.model.LauncherCard
import java.time.LocalDate

/**
 * Zero-dependency custom Canvas card for Continue Watching and Release Calendar rows.
 * Uses preallocated drawing objects and crisp focus ring geometry matching AppTileView.
 */
class MediaCardView(
    context: Context,
    val style: Style,
) : View(context) {

    enum class Style {
        CONTINUE_WATCHING,
        CALENDAR,
    }

    private val density = resources.displayMetrics.density
    private val cornerRadius = (if (style == Style.CONTINUE_WATCHING) 14f else 12f) * density
    private val focusStrokeWidth = 2.5f * density
    private val innerStrokeWidth = 1f * density
    private val strokeInset = 1.5f * density
    private val hairlineStrokeWidth = 1f * density

    private val cardRect = RectF()
    private val focusRect = RectF()
    private val innerFocusRect = RectF()
    private val progressTrackRect = RectF()
    private val progressFillRect = RectF()
    private val pillRect = RectF()
    private val badgeBgRect = RectF()
    private val badgeIconRect = RectF()
    private val cardClipPath = Path()
    private val badgeClipPath = Path()
    private val playPath = Path()
    private val artSrcRect = Rect()
    private val artDstRect = Rect()
    private val badgeSrcRect = Rect()
    private val badgeDstRect = Rect()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.FILL }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.FILL }
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.FILL }
    private val unreleasedVeilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = COLOR_UNRELEASED_VEIL
    }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = COLOR_GLYPH
    }
    private val glyphCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = COLOR_GLYPH_BG
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeWidth = hairlineStrokeWidth
        color = COLOR_BORDER_IDLE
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
    private val progressTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = COLOR_PROGRESS_TRACK
    }
    private val progressFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = COLOR_PROGRESS_FILL
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.FILL }
    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = COLOR_BADGE_BG
    }
    private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
        color = COLOR_BADGE_BORDER
    }

    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_TITLE
        textSize = (if (this@MediaCardView.style == Style.CONTINUE_WATCHING) 14f else 12.5f) * this@MediaCardView.density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_SUBTITLE
        textSize = (if (this@MediaCardView.style == Style.CONTINUE_WATCHING) 11f else 10.5f) * this@MediaCardView.density
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val pillTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 9.5f * this@MediaCardView.density
        letterSpacing = 0.06f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val resumeSuffix = context.getString(R.string.cd_resume_suffix)
    private val watchSuffix = context.getString(R.string.cd_watch_suffix)
    private val detailsSuffix = context.getString(R.string.cd_details_suffix)

    private var card: LauncherCard? = null
    private var artwork: Bitmap? = null
    private var appBadge: Bitmap? = null
    private var ellipsizedTitle: String = ""
    private var ellipsizedSubtitle: String = ""
    private var pillText: String = ""
    private var pillTextX: Float = 0f
    private var pillTextBaseline: Float = 0f
    private var titleX: Float = 0f
    private var titleBaseline: Float = 0f
    private var subtitleBaseline: Float = 0f
    private var accessibleLabel: String = ""

    var onSelect: ((LauncherCard) -> Unit)? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setWillNotDraw(false)
        setOnClickListener {
            card?.let { onSelect?.invoke(it) }
        }
    }

    fun bind(
        newCard: LauncherCard,
        initialArtwork: Bitmap?,
        badgeIcon: Bitmap?,
        today: LocalDate = LocalDate.now(),
    ) {
        card = newCard
        artwork = initialArtwork
        appBadge = badgeIcon

        val subtitle = when (style) {
            Style.CONTINUE_WATCHING -> CardFormatter.continueSubtitle(newCard)
            Style.CALENDAR -> CardFormatter.calendarSubtitle(newCard)
        }
        pillText = if (style == Style.CALENDAR) CardFormatter.calendarPill(newCard, today) else ""

        accessibleLabel = when (style) {
            Style.CONTINUE_WATCHING -> buildString {
                append(newCard.title)
                if (subtitle.isNotEmpty()) append(", ").append(subtitle)
                newCard.progress?.let { append(", ").append(it).append("%") }
                append(", ").append(resumeSuffix)
            }
            Style.CALENDAR -> buildString {
                append(newCard.title)
                if (pillText.isNotEmpty()) append(", ").append(pillText)
                if (subtitle.isNotEmpty()) append(", ").append(subtitle)
                append(", ").append(if (newCard.available) watchSuffix else detailsSuffix)
            }
        }
        contentDescription = accessibleLabel

        if (width > 0 && height > 0) {
            updateGeometry(width, height)
        }
        invalidate()
    }

    fun setArtwork(bitmap: Bitmap) {
        artwork = bitmap
        if (width > 0 && height > 0) {
            updateArtSrcRect()
        }
        invalidate()
    }

    fun setAppBadge(bitmap: Bitmap?) {
        appBadge = bitmap
        if (width > 0 && height > 0) {
            updateBadgeSrcRect()
        }
        invalidate()
    }

    fun boundCard(): LauncherCard? = card

    fun boundArtId(): String? = card?.artId

    fun boundPackageName(): String? = card?.packageName

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.text = accessibleLabel
        info.contentDescription = accessibleLabel
        info.isClickable = true
        info.isFocusable = true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        val targetScale = if (gainFocus) 1.035f else 1.0f
        animate()
            .scaleX(targetScale)
            .scaleY(targetScale)
            .setDuration(110L)
            .start()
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

        val scrimTop = cardRect.bottom - cardRect.height() * 0.72f
        scrimPaint.shader = LinearGradient(
            0f,
            scrimTop,
            0f,
            cardRect.bottom,
            0x00090B10,
            0xEA090B10.toInt(),
            Shader.TileMode.CLAMP,
        )

        val placeholderStart = if (style == Style.CONTINUE_WATCHING) 0xFF1D283A.toInt() else 0xFF1A2232.toInt()
        val placeholderEnd = if (style == Style.CONTINUE_WATCHING) 0xFF0F172A.toInt() else 0xFF111827.toInt()
        placeholderPaint.shader = LinearGradient(
            cardRect.left,
            cardRect.top,
            cardRect.right,
            cardRect.bottom,
            placeholderStart,
            placeholderEnd,
            Shader.TileMode.CLAMP,
        )

        artDstRect.set(
            cardRect.left.toInt(),
            cardRect.top.toInt(),
            cardRect.right.toInt(),
            cardRect.bottom.toInt(),
        )
        updateArtSrcRect()

        // Centered subtle play glyph for artwork fallback.
        val cx = cardRect.centerX()
        val cy = cardRect.top + cardRect.height() * 0.40f
        val tri = (if (style == Style.CONTINUE_WATCHING) 10f else 8f) * density
        playPath.reset()
        playPath.moveTo(cx - tri * 0.6f, cy - tri)
        playPath.lineTo(cx + tri * 1.05f, cy)
        playPath.lineTo(cx - tri * 0.6f, cy + tri)
        playPath.close()

        val hPad = (if (style == Style.CONTINUE_WATCHING) 12f else 10f) * density
        val maxTextW = (cardRect.width() - hPad * 2f).coerceAtLeast(0f)
        val current = card

        val rawTitle = current?.title ?: ""
        ellipsizedTitle = TextUtils.ellipsize(rawTitle, titlePaint, maxTextW, TextUtils.TruncateAt.END).toString()

        val rawSubtitle = when {
            current == null -> ""
            style == Style.CONTINUE_WATCHING -> CardFormatter.continueSubtitle(current)
            else -> CardFormatter.calendarSubtitle(current)
        }
        ellipsizedSubtitle = TextUtils.ellipsize(rawSubtitle, subtitlePaint, maxTextW, TextUtils.TruncateAt.END).toString()

        titleX = cardRect.left + hPad
        val subFm = subtitlePaint.fontMetrics
        val titleFm = titlePaint.fontMetrics

        if (style == Style.CONTINUE_WATCHING) {
            val barHeight = 3.5f * density
            val barBottom = cardRect.bottom - 9f * density
            progressTrackRect.set(
                cardRect.left + hPad,
                barBottom - barHeight,
                cardRect.right - hPad,
                barBottom,
            )
            val pct = (current?.progress ?: 0).coerceIn(0, 100) / 100f
            progressFillRect.set(
                progressTrackRect.left,
                progressTrackRect.top,
                progressTrackRect.left + progressTrackRect.width() * pct,
                progressTrackRect.bottom,
            )

            subtitleBaseline = progressTrackRect.top - 7f * density - subFm.descent
            val subTop = subtitleBaseline + subFm.ascent
            titleBaseline = subTop - 2.5f * density - titleFm.descent

            val badgeSize = 26f * density
            val badgePad = 8f * density
            badgeBgRect.set(
                cardRect.right - badgePad - badgeSize,
                cardRect.top + badgePad,
                cardRect.right - badgePad,
                cardRect.top + badgePad + badgeSize,
            )
            val iconInset = 3.5f * density
            badgeIconRect.set(
                badgeBgRect.left + iconInset,
                badgeBgRect.top + iconInset,
                badgeBgRect.right - iconInset,
                badgeBgRect.bottom - iconInset,
            )
            val badgeRadius = 6f * density
            badgeClipPath.reset()
            badgeClipPath.addRoundRect(badgeIconRect, badgeRadius, badgeRadius, Path.Direction.CW)
            badgeDstRect.set(
                badgeIconRect.left.toInt(),
                badgeIconRect.top.toInt(),
                badgeIconRect.right.toInt(),
                badgeIconRect.bottom.toInt(),
            )
            updateBadgeSrcRect()
        } else {
            subtitleBaseline = cardRect.bottom - 10f * density - subFm.descent
            val subTop = subtitleBaseline + subFm.ascent
            titleBaseline = subTop - 2f * density - titleFm.descent

            val pillH = 20f * density
            val pillPadX = 8f * density
            val pillW = (pillTextPaint.measureText(pillText) + pillPadX * 2f).coerceAtMost(cardRect.width() - 16f * density)
            val pillLeft = cardRect.left + 9f * density
            val pillTop = cardRect.top + 9f * density
            pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
            val pillFm = pillTextPaint.fontMetrics
            pillTextBaseline = pillRect.centerY() - (pillFm.ascent + pillFm.descent) * 0.5f
            pillTextX = pillRect.centerX() - pillTextPaint.measureText(pillText) * 0.5f
        }
    }

    private fun updateArtSrcRect() {
        val bmp = artwork ?: return
        val dstW = cardRect.width()
        val dstH = cardRect.height()
        if (dstW <= 0f || dstH <= 0f || bmp.width <= 0 || bmp.height <= 0) {
            artSrcRect.set(0, 0, bmp.width, bmp.height)
            return
        }
        val srcAspect = bmp.width.toFloat() / bmp.height.toFloat()
        val dstAspect = dstW / dstH
        if (srcAspect > dstAspect) {
            val cropW = (bmp.height * dstAspect).toInt().coerceIn(1, bmp.width)
            val left = (bmp.width - cropW) / 2
            artSrcRect.set(left, 0, left + cropW, bmp.height)
        } else {
            val cropH = (bmp.width / dstAspect).toInt().coerceIn(1, bmp.height)
            val top = (bmp.height - cropH) / 2
            artSrcRect.set(0, top, bmp.width, top + cropH)
        }
    }

    private fun updateBadgeSrcRect() {
        val badge = appBadge ?: return
        badgeSrcRect.set(0, 0, badge.width, badge.height)
    }

    override fun onDraw(canvas: Canvas) {
        val current = card ?: return
        val focused = isFocused

        bgPaint.color = if (focused) COLOR_BG_FOCUSED else COLOR_BG_IDLE
        canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, bgPaint)

        val saveCount = canvas.save()
        canvas.clipPath(cardClipPath)

        val bmp = artwork
        if (bmp != null && !bmp.isRecycled) {
            canvas.drawBitmap(bmp, artSrcRect, artDstRect, artPaint)
        } else {
            canvas.drawRect(cardRect, placeholderPaint)
            val glyphRadius = (if (style == Style.CONTINUE_WATCHING) 20f else 16f) * density
            canvas.drawCircle(cardRect.centerX(), cardRect.top + cardRect.height() * 0.40f, glyphRadius, glyphCirclePaint)
            canvas.drawPath(playPath, glyphPaint)
        }

        if (style == Style.CALENDAR && !current.available) {
            canvas.drawRect(cardRect, unreleasedVeilPaint)
        }

        canvas.drawRect(cardRect, scrimPaint)

        if (style == Style.CONTINUE_WATCHING) {
            val badge = appBadge
            if (badge != null && !badge.isRecycled) {
                val badgeRadius = 7.5f * density
                canvas.drawRoundRect(badgeBgRect, badgeRadius, badgeRadius, badgeBgPaint)
                canvas.drawRoundRect(badgeBgRect, badgeRadius, badgeRadius, badgeBorderPaint)
                val badgeSave = canvas.save()
                canvas.clipPath(badgeClipPath)
                canvas.drawBitmap(badge, badgeSrcRect, badgeDstRect, artPaint)
                canvas.restoreToCount(badgeSave)
            }

            if (current.progress != null) {
                val barRadius = progressTrackRect.height() * 0.5f
                canvas.drawRoundRect(progressTrackRect, barRadius, barRadius, progressTrackPaint)
                if (progressFillRect.width() > 0f) {
                    canvas.drawRoundRect(progressFillRect, barRadius, barRadius, progressFillPaint)
                }
            }
        } else if (pillText.isNotEmpty()) {
            val isAvail = current.available
            pillBgPaint.color = if (isAvail) COLOR_PILL_AVAIL_BG else COLOR_PILL_UPCOMING_BG
            pillBorderPaint.color = if (isAvail) COLOR_PILL_AVAIL_BORDER else COLOR_PILL_UPCOMING_BORDER
            pillTextPaint.color = if (isAvail) COLOR_PILL_AVAIL_TEXT else COLOR_PILL_UPCOMING_TEXT
            val pillRadius = pillRect.height() * 0.5f
            canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillBgPaint)
            canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillBorderPaint)
            canvas.drawText(pillText, pillTextX, pillTextBaseline, pillTextPaint)
        }

        canvas.drawText(ellipsizedTitle, titleX, titleBaseline, titlePaint)
        if (ellipsizedSubtitle.isNotEmpty()) {
            canvas.drawText(ellipsizedSubtitle, titleX, subtitleBaseline, subtitlePaint)
        }

        canvas.restoreToCount(saveCount)

        if (focused) {
            canvas.drawRoundRect(innerFocusRect, cornerRadius, cornerRadius, innerRingPaint)
            canvas.drawRoundRect(
                focusRect,
                cornerRadius + focusStrokeWidth * 0.5f,
                cornerRadius + focusStrokeWidth * 0.5f,
                focusRingPaint,
            )
        } else {
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, borderPaint)
        }
    }

    companion object {
        const val CONTINUE_WIDTH_DP = 252
        const val CONTINUE_HEIGHT_DP = 142
        const val CALENDAR_WIDTH_DP = 210
        const val CALENDAR_HEIGHT_DP = 118

        private const val COLOR_BG_IDLE = 0xFF141821.toInt()
        private const val COLOR_BG_FOCUSED = 0xFF1C2333.toInt()
        private const val COLOR_BORDER_IDLE = 0x22FFFFFF
        private const val COLOR_FOCUS_RING = 0xFFFFFFFF.toInt()
        private const val COLOR_FOCUS_INNER = 0x55FFFFFF
        private const val COLOR_TITLE = 0xFFF8FAFC.toInt()
        private const val COLOR_SUBTITLE = 0xFFCBD5E1.toInt()
        private const val COLOR_UNRELEASED_VEIL = 0x4D090B10
        private const val COLOR_GLYPH_BG = 0x33FFFFFF
        private const val COLOR_GLYPH = 0xCCE2E8F0.toInt()
        private const val COLOR_PROGRESS_TRACK = 0x44FFFFFF
        private const val COLOR_PROGRESS_FILL = 0xFF38BDF8.toInt()
        private const val COLOR_BADGE_BG = 0xCC0B1018.toInt()
        private const val COLOR_BADGE_BORDER = 0x33FFFFFF
        private const val COLOR_PILL_AVAIL_BG = 0xE6065F46.toInt()
        private const val COLOR_PILL_AVAIL_BORDER = 0x6634D399
        private const val COLOR_PILL_AVAIL_TEXT = 0xFFECFDF5.toInt()
        private const val COLOR_PILL_UPCOMING_BG = 0xD91E293B.toInt()
        private const val COLOR_PILL_UPCOMING_BORDER = 0x40FFFFFF
        private const val COLOR_PILL_UPCOMING_TEXT = 0xFFE2E8F0.toInt()
    }
}
