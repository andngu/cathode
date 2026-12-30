package dev.cathode.bridge.accessibility

import android.view.accessibility.AccessibilityEvent
import dev.cathode.bridge.launcher.LauncherCard
import dev.cathode.bridge.model.AccessibilityBridgeEvent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Bounded event bus forwarding ONLY:
 * - TYPE_WINDOW_STATE_CHANGED
 * - TYPE_WINDOW_CONTENT_CHANGED
 * - TYPE_VIEW_FOCUSED
 * - TYPE_PLAYBACK_CHANGED
 * - launcher.resume (saved macro fallback for a selected feed card)
 * - remote.goodnight (opt-in physical Goodnight button trigger, no key content)
 * - user.activity (physical remote keydown signal, no key content)
 *
 * Applies rate-limiting/coalescing to high-frequency TYPE_WINDOW_CONTENT_CHANGED bursts and
 * same-state TYPE_PLAYBACK_CHANGED ticks while delivering window state and focus changes immediately.
 */
class EventHub(
    private val contentChangedMinIntervalMs: Long = DEFAULT_CONTENT_CHANGED_INTERVAL_MS,
    private val playbackChangedMinIntervalMs: Long = DEFAULT_PLAYBACK_CHANGED_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val _events = MutableSharedFlow<AccessibilityBridgeEvent>(
        replay = 0,
        extraBufferCapacity = BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<AccessibilityBridgeEvent> = _events.asSharedFlow()
    val subscriberCount = _events.subscriptionCount

    // Bounded cache of last content-changed emission timestamps keyed by (packageName, windowId).
    private val lastContentEmitMs = LinkedHashMap<String, Long>(32, 0.75f, true)
    // Bounded cache of last playback-changed emission timestamps keyed by (packageName, state).
    private val lastPlaybackEmitMs = LinkedHashMap<String, Long>(16, 0.75f, true)

    fun onAccessibilityEvent(event: AccessibilityEvent?): Boolean {
        if (event == null) return false
        val typeName = mapEventType(event.eventType) ?: return false

        val text = event.text
            ?.asSequence()
            ?.mapNotNull { it?.toString()?.trim() }
            ?.filter { it.isNotEmpty() }
            ?.joinToString(" ")
            ?.takeIf { it.isNotEmpty() }
            ?.take(MAX_EVENT_TEXT_LENGTH)

        val contentDescription = event.contentDescription
            ?.toString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(MAX_EVENT_TEXT_LENGTH)

        return publish(
            type = typeName,
            packageName = event.packageName?.toString(),
            className = event.className?.toString(),
            windowId = event.windowId.takeIf { it >= 0 },
            text = text,
            contentDescription = contentDescription,
        )
    }

    fun publish(
        type: String,
        packageName: String? = null,
        className: String? = null,
        windowId: Int? = null,
        text: String? = null,
        contentDescription: String? = null,
        media: LauncherCard? = null,
    ): Boolean {
        if (type !in ALLOWED_EVENT_TYPES) return false

        val now = clockMs()
        if (type == TYPE_WINDOW_CONTENT_CHANGED) {
            synchronized(lastContentEmitMs) {
                val key = "${packageName.orEmpty()}#${windowId ?: -1}"
                val prev = lastContentEmitMs[key]
                if (prev != null && now - prev < contentChangedMinIntervalMs) {
                    return false
                }
                lastContentEmitMs[key] = now
                if (lastContentEmitMs.size > MAX_TRACKED_WINDOWS) {
                    val oldestKey = lastContentEmitMs.entries.firstOrNull()?.key
                    if (oldestKey != null) lastContentEmitMs.remove(oldestKey)
                }
            }
        }

        if (type == TYPE_PLAYBACK_CHANGED) {
            synchronized(lastPlaybackEmitMs) {
                val key = "${packageName.orEmpty()}#${text.orEmpty()}"
                val prev = lastPlaybackEmitMs[key]
                if (prev != null && now - prev < playbackChangedMinIntervalMs) {
                    return false
                }
                lastPlaybackEmitMs[key] = now
                if (lastPlaybackEmitMs.size > MAX_TRACKED_WINDOWS) {
                    val oldestKey = lastPlaybackEmitMs.entries.firstOrNull()?.key
                    if (oldestKey != null) lastPlaybackEmitMs.remove(oldestKey)
                }
            }
        }

        val isKeySignal = type == TYPE_REMOTE_GOODNIGHT || type == TYPE_USER_ACTIVITY
        val bridgeEvent = AccessibilityBridgeEvent(
            type = type,
            timestampMs = now,
            packageName = if (isKeySignal) null else packageName?.take(MAX_EVENT_TEXT_LENGTH),
            className = if (isKeySignal) null else className?.take(MAX_EVENT_TEXT_LENGTH),
            windowId = if (isKeySignal) null else windowId,
            text = if (isKeySignal) null else text?.take(MAX_EVENT_TEXT_LENGTH),
            contentDescription = if (isKeySignal) null else contentDescription?.take(MAX_EVENT_TEXT_LENGTH),
            media = if (isKeySignal) null else media?.copy(uri = null, macro = null),
        )
        return _events.tryEmit(bridgeEvent)
    }

    fun clearState() {
        synchronized(lastContentEmitMs) {
            lastContentEmitMs.clear()
        }
        synchronized(lastPlaybackEmitMs) {
            lastPlaybackEmitMs.clear()
        }
    }

    companion object {
        const val TYPE_WINDOW_STATE_CHANGED = "TYPE_WINDOW_STATE_CHANGED"
        const val TYPE_WINDOW_CONTENT_CHANGED = "TYPE_WINDOW_CONTENT_CHANGED"
        const val TYPE_VIEW_FOCUSED = "TYPE_VIEW_FOCUSED"
        const val TYPE_PLAYBACK_CHANGED = "TYPE_PLAYBACK_CHANGED"

        const val TYPE_LAUNCHER_RESUME = "launcher.resume"
        const val TYPE_REMOTE_GOODNIGHT = "remote.goodnight"
        const val TYPE_USER_ACTIVITY = "user.activity"

        val ALLOWED_EVENT_TYPES = setOf(
            TYPE_LAUNCHER_RESUME,
            TYPE_REMOTE_GOODNIGHT,
            TYPE_USER_ACTIVITY,
            TYPE_WINDOW_STATE_CHANGED,
            TYPE_WINDOW_CONTENT_CHANGED,
            TYPE_VIEW_FOCUSED,
            TYPE_PLAYBACK_CHANGED,
        )

        const val BUFFER_CAPACITY = 64
        const val DEFAULT_CONTENT_CHANGED_INTERVAL_MS = 16L
        const val DEFAULT_PLAYBACK_CHANGED_INTERVAL_MS = 50L
        const val MAX_EVENT_TEXT_LENGTH = 256
        private const val MAX_TRACKED_WINDOWS = 32

        fun mapEventType(eventType: Int): String? = when (eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> TYPE_WINDOW_STATE_CHANGED
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> TYPE_WINDOW_CONTENT_CHANGED
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> TYPE_VIEW_FOCUSED
            else -> null
        }
    }
}
