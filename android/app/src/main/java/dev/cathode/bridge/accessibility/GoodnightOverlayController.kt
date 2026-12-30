package dev.cathode.bridge.accessibility

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import dev.cathode.bridge.model.OverlayRequestDto

data class ValidatedOverlayState(
    val visible: Boolean,
    val title: String,
    val status: String,
    val step: Int,
    val total: Int,
    val progress: Float,
    val hint: String,
    val ttlMs: Long,
)

/**
 * Pure validation and sanitization for `POST /overlay` requests so it can be unit-tested on JVM.
 */
object OverlayRequestValidator {
    const val MAX_TITLE_LEN = 64
    const val MAX_STATUS_LEN = 120
    const val MAX_HINT_LEN = 120
    const val MAX_STEPS = 64
    const val DEFAULT_TTL_MS = 45_000L
    const val MIN_TTL_MS = 5_000L
    const val MAX_TTL_MS = 180_000L

    fun validate(request: OverlayRequestDto): ValidatedOverlayState? {
        val rawProgress = request.progress
        if (rawProgress != null && !rawProgress.isFinite()) return null
        val step = (request.step ?: 0).coerceIn(0, MAX_STEPS)
        val total = (request.total ?: 0).coerceIn(0, MAX_STEPS)
        val computedProgress = when {
            rawProgress != null -> rawProgress.coerceIn(0f, 1f)
            total > 0 -> (step.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
        val ttl = (request.ttlMs ?: DEFAULT_TTL_MS).coerceIn(MIN_TTL_MS, MAX_TTL_MS)
        return ValidatedOverlayState(
            visible = request.visible,
            title = sanitizeText(request.title, MAX_TITLE_LEN)
                .ifEmpty { GoodnightOverlayView.DEFAULT_TITLE },
            status = sanitizeText(request.status, MAX_STATUS_LEN)
                .ifEmpty { GoodnightOverlayView.DEFAULT_STATUS },
            step = step,
            total = total,
            progress = computedProgress,
            hint = if (request.hint != null) {
                sanitizeText(request.hint, MAX_HINT_LEN)
            } else {
                GoodnightOverlayView.DEFAULT_HINT
            },
            ttlMs = ttl,
        )
    }

    internal fun sanitizeText(raw: String?, maxLen: Int): String {
        if (raw == null) return ""
        val cleaned = buildString(raw.length.coerceAtMost(maxLen)) {
            for (ch in raw) {
                if (length >= maxLen) break
                if (!ch.isISOControl()) append(ch)
            }
        }
        return cleaned.trim()
    }
}

/**
 * Manages the non-focusable, non-touchable `TYPE_ACCESSIBILITY_OVERLAY` window hosted by
 * [CathodeAccessibilityService].
 *
 * Underlying apps keep input focus and full accessibility visibility underneath the overlay.
 * A watchdog timer, instant dismiss on `user.activity`, WebSocket disconnect cleanup, and service
 * teardown cleanup ensure the overlay can never get stuck on screen.
 */
class GoodnightOverlayController(
    private val context: Context,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var overlayView: GoodnightOverlayView? = null
    private var attached: Boolean = false

    private val watchdogRunnable = Runnable {
        Log.i(TAG, "Goodnight overlay watchdog expired; dismissing")
        hideOnMain(animate = true)
    }

    fun update(state: ValidatedOverlayState): Boolean {
        if (!state.visible) {
            hide(animate = true)
            return true
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return showOrUpdateOnMain(state)
        }
        var ok = false
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                ok = showOrUpdateOnMain(state)
            } finally {
                latch.countDown()
            }
        }
        latch.await(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        return ok
    }

    fun hide(animate: Boolean = false) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideOnMain(animate)
        } else {
            mainHandler.post { hideOnMain(animate) }
        }
    }

    private fun showOrUpdateOnMain(state: ValidatedOverlayState): Boolean {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val view = overlayView ?: GoodnightOverlayView(context).also { overlayView = it }

        view.animate().cancel()
        view.applyState(
            title = state.title,
            status = state.status,
            step = state.step,
            total = state.total,
            progress = state.progress,
            hint = state.hint,
        )

        if (!attached) {
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            view.alpha = 0f
            try {
                wm.addView(view, params)
                attached = true
                view.startAnimations()
                view.animate()
                    .alpha(1f)
                    .setDuration(FADE_IN_MS)
                    .start()
            } catch (e: Exception) {
                Log.w(TAG, "Unable to attach Goodnight overlay: ${e.message}")
                overlayView = null
                attached = false
                return false
            }
        } else if (view.alpha < 1f) {
            view.animate().alpha(1f).setDuration(FADE_IN_MS).start()
        }

        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, state.ttlMs)
        return true
    }

    private fun hideOnMain(animate: Boolean) {
        mainHandler.removeCallbacks(watchdogRunnable)
        val view = overlayView ?: return
        if (!attached) {
            overlayView = null
            return
        }
        view.animate().cancel()
        if (!animate) {
            removeViewNow(view)
            return
        }
        view.animate()
            .alpha(0f)
            .setDuration(FADE_OUT_MS)
            .withEndAction { removeViewNow(view) }
            .start()
    }

    private fun removeViewNow(view: GoodnightOverlayView) {
        view.stopAnimations()
        if (attached) {
            try {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                wm?.removeViewImmediate(view)
            } catch (_: Exception) {
                // Already detached.
            }
            attached = false
        }
        if (overlayView === view) {
            overlayView = null
        }
    }

    companion object {
        private const val TAG = "GoodnightOverlay"
        private const val FADE_IN_MS = 240L
        private const val FADE_OUT_MS = 200L
    }
}
