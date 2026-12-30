package dev.cathode.bridge.media

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.cathode.bridge.model.PlaybackStateDto

class MediaPlaybackController(
    private val context: Context,
    private val elapsedRealtimeClock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val listenerComponent = ComponentName(context, CathodeMediaListenerService::class.java)
    private val listenerLock = Any()
    private val callbackHandler = Handler(Looper.getMainLooper())
    private var sessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private val registeredCallbacks = ArrayList<Pair<MediaController, MediaController.Callback>>()
    private var onPlaybackChanged: ((state: String, packageName: String?) -> Unit)? = null

    fun startListening(onChanged: (state: String, packageName: String?) -> Unit) {
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
        synchronized(listenerLock) {
            stopListeningLocked(manager)
            onPlaybackChanged = onChanged
            val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
                synchronized(listenerLock) {
                    if (onPlaybackChanged == null) return@OnActiveSessionsChangedListener
                    replaceCallbacksLocked(controllers.orEmpty())
                }
                val best = selectBestController(controllers.orEmpty())
                onChanged(mapState(best?.playbackState?.state), best?.packageName)
            }
            try {
                manager.addOnActiveSessionsChangedListener(listener, listenerComponent, callbackHandler)
                sessionsListener = listener
                val initial = try {
                    manager.getActiveSessions(listenerComponent)
                } catch (_: Exception) {
                    emptyList()
                }
                replaceCallbacksLocked(initial)
            } catch (e: SecurityException) {
                Log.d(TAG, "Notification listener access not granted for media events: ${e.message}")
                sessionsListener = null
                onPlaybackChanged = null
            } catch (e: Exception) {
                Log.w(TAG, "Unable to listen for active media sessions: ${e.message}")
                sessionsListener = null
                onPlaybackChanged = null
            }
        }
    }

    fun stopListening() {
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        synchronized(listenerLock) {
            stopListeningLocked(manager)
        }
    }

    private fun stopListeningLocked(manager: MediaSessionManager?) {
        onPlaybackChanged = null
        val listener = sessionsListener
        sessionsListener = null
        if (listener != null && manager != null) {
            try {
                manager.removeOnActiveSessionsChangedListener(listener)
            } catch (_: Exception) {
                // Already removed.
            }
        }
        clearCallbacksLocked()
    }

    private fun clearCallbacksLocked() {
        for ((controller, cb) in registeredCallbacks) {
            try {
                controller.unregisterCallback(cb)
            } catch (_: Exception) {
                // Session already destroyed.
            }
        }
        registeredCallbacks.clear()
    }

    private fun replaceCallbacksLocked(controllers: List<MediaController>) {
        clearCallbacksLocked()
        val notify = onPlaybackChanged ?: return
        for (controller in controllers) {
            val pkg = controller.packageName
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    notify(mapState(state?.state), pkg)
                }

                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    notify(mapState(controller.playbackState?.state), pkg)
                }
            }
            try {
                controller.registerCallback(cb, callbackHandler)
                registeredCallbacks.add(controller to cb)
            } catch (_: Exception) {
                // Controller may have died between enumeration and registration.
            }
        }
    }

    fun getPlaybackState(): PlaybackStateDto {
        val controllers = activeControllersOrNull() ?: return PlaybackStateDto(available = false)
        val controller = selectBestController(controllers)
            ?: return PlaybackStateDto(available = true, state = STATE_IDLE, playing = false)

        val pbState = controller.playbackState
        val metadata = controller.metadata
        val stateName = mapState(pbState?.state)
        val playing = stateName == STATE_PLAYING
        val positionMs = computePositionMs(pbState, elapsedRealtimeClock())
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)
            ?.takeIf { it > 0L }
            ?: 0L
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }

        return PlaybackStateDto(
            available = true,
            state = stateName,
            playing = playing,
            positionMs = positionMs,
            durationMs = durationMs,
            title = title,
            packageName = controller.packageName,
        )
    }

    fun seekTo(positionMs: Long): Boolean {
        val controllers = activeControllersOrNull() ?: return false
        val controller = selectBestController(controllers) ?: return false
        return try {
            controller.transportControls.seekTo(positionMs.coerceAtLeast(0L))
            true
        } catch (e: Exception) {
            Log.w(TAG, "seekTo failed for ${controller.packageName}: ${e.message}")
            false
        }
    }

    private fun activeControllersOrNull(): List<MediaController>? {
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return null
        return try {
            manager.getActiveSessions(listenerComponent)
        } catch (e: SecurityException) {
            Log.d(TAG, "Notification listener access not granted: ${e.message}")
            null
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query active media sessions: ${e.message}")
            null
        }
    }

    companion object {
        private const val TAG = "MediaPlaybackController"

        const val STATE_PLAYING = "playing"
        const val STATE_PAUSED = "paused"
        const val STATE_BUFFERING = "buffering"
        const val STATE_STOPPED = "stopped"
        const val STATE_IDLE = "idle"

        internal fun selectBestController(controllers: List<MediaController>): MediaController? {
            if (controllers.isEmpty()) return null
            return controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                ?: controllers.firstOrNull {
                    val s = it.playbackState?.state
                    s == PlaybackState.STATE_BUFFERING || s == PlaybackState.STATE_CONNECTING
                }
                ?: controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PAUSED }
                ?: controllers.firstOrNull()
        }

        internal fun mapState(state: Int?): String = when (state) {
            PlaybackState.STATE_PLAYING -> STATE_PLAYING
            PlaybackState.STATE_PAUSED -> STATE_PAUSED
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_CONNECTING,
            -> STATE_BUFFERING
            PlaybackState.STATE_STOPPED -> STATE_STOPPED
            else -> STATE_IDLE
        }

        internal fun computePositionMs(pbState: PlaybackState?, nowElapsedRealtimeMs: Long): Long {
            if (pbState == null) return 0L
            val basePosition = pbState.position
            if (basePosition == PlaybackState.PLAYBACK_POSITION_UNKNOWN || basePosition < 0L) {
                return 0L
            }
            if (pbState.state == PlaybackState.STATE_PLAYING && pbState.lastPositionUpdateTime > 0L) {
                val elapsed = (nowElapsedRealtimeMs - pbState.lastPositionUpdateTime).coerceAtLeast(0L)
                val speed = pbState.playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f
                val interpolated = basePosition + (elapsed * speed).toLong()
                return interpolated.coerceAtLeast(0L)
            }
            return basePosition.coerceAtLeast(0L)
        }
    }
}
