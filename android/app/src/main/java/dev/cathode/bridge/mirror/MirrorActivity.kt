package dev.cathode.bridge.mirror

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlin.math.roundToInt

/**
 * Full-screen hardware-accelerated receiver surface for PC→TV screen mirroring.
 */
class MirrorActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var rootContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusPill: TextView

    private var videoWidth: Int = 0
    private var videoHeight: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setPreferMinimalPostProcessing(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val density = resources.displayMetrics.density
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@MirrorActivity)
        }
        rootContainer.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )

        statusPill = TextView(this).apply {
            text = "Cathode Mirror · Press Back to exit"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(
                (14 * density).roundToInt(),
                (7 * density).roundToInt(),
                (14 * density).roundToInt(),
                (7 * density).roundToInt(),
            )
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B30B1018"))
                cornerRadius = 18 * density
                setStroke((1 * density).roundToInt().coerceAtLeast(1), Color.parseColor("#33FFFFFF"))
            }
            alpha = 1f
        }
        val pillLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply {
            topMargin = (24 * density).roundToInt()
            rightMargin = (28 * density).roundToInt()
        }
        rootContainer.addView(statusPill, pillLp)

        rootContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyAspectRatio()
        }

        setContentView(rootContainer)
        hideSystemUi()
        MirrorSessionManager.registerActivity(this)

        statusPill.postDelayed({
            if (!isFinishing && !isDestroyed) {
                statusPill.animate()
                    .alpha(0f)
                    .setDuration(450L)
                    .withEndAction { statusPill.visibility = View.GONE }
                    .start()
            }
        }, 3_000L)
    }

    override fun onDestroy() {
        MirrorSessionManager.unregisterActivity(this)
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            MirrorSessionManager.stopSession(notifyRemote = true)
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        MirrorSessionManager.stopSession(notifyRemote = true)
        finish()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        MirrorSessionManager.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        MirrorSessionManager.attachSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        MirrorSessionManager.detachSurface(holder.surface)
    }

    fun updateVideoAspect(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            videoWidth = width
            videoHeight = height
            applyAspectRatio()
        }
    }

    fun finishFromSession() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                finish()
            }
        }
    }

    private fun applyAspectRatio() {
        val parentW = rootContainer.width
        val parentH = rootContainer.height
        if (parentW <= 0 || parentH <= 0 || videoWidth <= 0 || videoHeight <= 0) return

        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val parentAspect = parentW.toFloat() / parentH.toFloat()
        val targetW: Int
        val targetH: Int
        if (videoAspect > parentAspect) {
            targetW = parentW
            targetH = (parentW / videoAspect).roundToInt().coerceIn(1, parentH)
        } else {
            targetH = parentH
            targetW = (parentH * videoAspect).roundToInt().coerceIn(1, parentW)
        }
        val lp = surfaceView.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
    }
}
