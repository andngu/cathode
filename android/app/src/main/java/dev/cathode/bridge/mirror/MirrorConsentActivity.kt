package dev.cathode.bridge.mirror

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Transparent activity that displays Android's standard `MediaProjection` consent dialog.
 * Never auto-clicks or bypasses user consent.
 */
class MirrorConsentActivity : Activity() {
    private var sessionId: Long = -1L
    private var resultDelivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionId = intent.getLongExtra(EXTRA_SESSION_ID, -1L)
        if (sessionId <= 0L) {
            finish()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm == null) {
            resultDelivered = true
            TvMirrorSessionManager.onConsentDenied(sessionId)
            finish()
            return
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch screen capture consent: ${e.message}")
            resultDelivered = true
            TvMirrorSessionManager.onConsentDenied(sessionId)
            finish()
        }
    }

    @Deprecated("Uses platform startActivityForResult for lightweight transparent consent activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_MEDIA_PROJECTION) return
        resultDelivered = true
        if (resultCode == RESULT_OK && data != null) {
            try {
                ContextCompat.startForegroundService(
                    this,
                    MirrorCaptureService.createStartIntent(this, sessionId, resultCode, data),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start MirrorCaptureService: ${e.message}")
                TvMirrorSessionManager.onConsentDenied(sessionId)
            }
        } else {
            TvMirrorSessionManager.onConsentDenied(sessionId)
        }
        finish()
    }

    override fun onDestroy() {
        if (!resultDelivered && sessionId > 0L) {
            TvMirrorSessionManager.onConsentDenied(sessionId)
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MirrorConsent"
        private const val REQ_MEDIA_PROJECTION = 7102
        const val EXTRA_SESSION_ID = "session_id"
    }
}
