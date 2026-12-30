package dev.cathode.bridge.mirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Foreground service holding `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` while TV→PC screen
 * mirroring runs (mandatory on Android 10+ and enforced strictly on Android 14).
 */
class MirrorCaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                TvMirrorSessionManager.stopSession(notifyRemote = true)
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val sessionId = intent.getLongExtra(EXTRA_SESSION_ID, -1L)
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                ensureChannel()
                val notification = buildNotification()
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIF_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                        )
                    } else {
                        startForeground(NOTIF_ID, notification)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to enter mediaProjection foreground service: ${e.message}")
                    TvMirrorSessionManager.onConsentDenied(sessionId)
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (resultData == null || sessionId <= 0L) {
                    TvMirrorSessionManager.onConsentDenied(sessionId)
                    stopForegroundCompat()
                    stopSelf()
                    return START_NOT_STICKY
                }

                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                val projection = try {
                    mpm?.getMediaProjection(resultCode, resultData)
                } catch (e: Exception) {
                    Log.w(TAG, "getMediaProjection failed: ${e.message}")
                    null
                }
                if (projection == null) {
                    TvMirrorSessionManager.onConsentDenied(sessionId)
                    stopForegroundCompat()
                    stopSelf()
                    return START_NOT_STICKY
                }
                TvMirrorSessionManager.attachProjection(sessionId, projection, this)
                return START_NOT_STICKY
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopForegroundCompat()
        super.onDestroy()
    }

    fun stopCaptureService() {
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Cathode TV Mirror",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active while mirroring the TV screen to your PC"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, MirrorCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stopPi = PendingIntent.getService(this, 1, stopIntent, piFlags)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Cathode TV Mirror")
            .setContentText("Streaming screen to PC")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Stop",
                    stopPi,
                ).build(),
            )
            .build()
    }

    companion object {
        private const val TAG = "MirrorCaptureService"
        private const val CHANNEL_ID = "cathode_mirror_tv"
        private const val NOTIF_ID = 4207
        const val ACTION_START = "dev.cathode.bridge.mirror.START_CAPTURE"
        const val ACTION_STOP = "dev.cathode.bridge.mirror.STOP_CAPTURE"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        fun createStartIntent(
            context: Context,
            sessionId: Long,
            resultCode: Int,
            resultData: Intent,
        ): Intent = Intent(context, MirrorCaptureService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_SESSION_ID, sessionId)
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
        }
    }
}
