package dev.cathode.bridge.accessibility

import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import dev.cathode.bridge.model.NodeAction
import dev.cathode.bridge.model.TreeNodeDto

/**
 * Minimal abstraction over [AccessibilityNodeInfo] so [NodeRegistry] can be unit tested
 * deterministically on the JVM while enforcing strict lifecycle recycling on Android.
 */
interface AccessibilityNodeHandle {
    val windowId: Int
    val isEnabled: Boolean
    val isFocused: Boolean
    val isFocusable: Boolean
    val isClickable: Boolean
    val isVisibleToUser: Boolean

    fun refresh(): Boolean
    fun performFocus(): Boolean
    fun performClick(): Boolean
    fun performSetProgress(value: Float): Boolean = false
    fun release()
}

class AndroidAccessibilityNodeHandle(
    private val node: AccessibilityNodeInfo,
) : AccessibilityNodeHandle {
    @Volatile
    private var released = false

    override val windowId: Int
        get() = if (released) -1 else node.windowId

    override val isEnabled: Boolean
        get() = !released && node.isEnabled

    override val isFocused: Boolean
        get() = !released && node.isFocused

    override val isFocusable: Boolean
        get() = !released && node.isFocusable

    override val isClickable: Boolean
        get() = !released && node.isClickable

    override val isVisibleToUser: Boolean
        get() = !released && node.isVisibleToUser

    override fun refresh(): Boolean {
        if (released) return false
        return try {
            node.refresh()
        } catch (_: Exception) {
            false
        }
    }

    override fun performFocus(): Boolean {
        if (released) return false
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        } catch (_: Exception) {
            false
        }
    }

    override fun performClick(): Boolean {
        if (released) return false
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {
            false
        }
    }

    override fun performSetProgress(value: Float): Boolean {
        if (released || !value.isFinite()) return false
        return try {
            val args = Bundle().apply {
                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value)
            }
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)
        } catch (_: Exception) {
            false
        }
    }

    override fun release() {
        if (released) return
        released = true
        safeRecycle(node)
    }

    companion object {
        @Suppress("DEPRECATION")
        fun safeRecycle(node: AccessibilityNodeInfo?) {
            if (node == null) return
            // API 33+ turned AccessibilityNodeInfo.recycle() into a deprecated no-op.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                try {
                    node.recycle()
                } catch (_: IllegalStateException) {
                    // Already recycled.
                }
            }
        }
    }
}

data class PendingSnapshotNode(
    val dtoWithoutId: TreeNodeDto,
    val handle: AccessibilityNodeHandle,
    val expectedWindowId: Int,
)

data class ActionOutcome(
    val ok: Boolean,
    val focused: Boolean? = null,
)

/**
 * Bounded, generation-versioned registry mapping snapshot node IDs to live accessibility handles.
 *
 * Safety invariants:
 * - Retains at most ONE snapshot at a time, capped at [maxNodes], preventing unbounded memory growth.
 * - Replaces/releases all previous handles whenever a new snapshot is recorded or invalidated.
 * - Rejects actions against expired snapshots, invalidated windows, detached nodes (`refresh() == false`),
 *   or nodes whose window ID changed since snapshot capture.
 */
class NodeRegistry(
    private val maxNodes: Int = DEFAULT_MAX_NODES,
    private val snapshotTtlMs: Long = DEFAULT_SNAPSHOT_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class StoredEntry(
        val handle: AccessibilityNodeHandle,
        val expectedWindowId: Int,
    )

    private var generation: Long = 0L
    private var snapshotCreatedAtMs: Long = 0L
    private val entries = LinkedHashMap<String, StoredEntry>()

    @Synchronized
    fun replaceSnapshot(nodes: List<PendingSnapshotNode>): List<TreeNodeDto> {
        releaseAllLocked()
        generation += 1L
        snapshotCreatedAtMs = clockMs()

        val result = ArrayList<TreeNodeDto>(minOf(nodes.size, maxNodes))
        for ((index, pending) in nodes.withIndex()) {
            if (index >= maxNodes) {
                // Always release excess handles so none leak.
                pending.handle.release()
                continue
            }
            val id = "g$generation-n$index"
            entries[id] = StoredEntry(
                handle = pending.handle,
                expectedWindowId = pending.expectedWindowId,
            )
            result.add(pending.dtoWithoutId.copy(id = id))
        }
        return result
    }

    @Synchronized
    fun performAction(id: String, action: NodeAction, value: Float? = null): Boolean =
        performActionDetailed(id, action, value).ok

    @Synchronized
    fun performActionDetailed(id: String, action: NodeAction, value: Float? = null): ActionOutcome {
        if (entries.isEmpty()) return ActionOutcome(ok = false)

        val now = clockMs()
        if (now - snapshotCreatedAtMs > snapshotTtlMs) {
            releaseAllLocked()
            return ActionOutcome(ok = false)
        }

        val entry = entries[id] ?: return ActionOutcome(ok = false)
        val handle = entry.handle

        // Verify the underlying view is still attached and live before acting.
        if (!handle.refresh()) {
            entries.remove(id)?.handle?.release()
            return ActionOutcome(ok = false)
        }

        if (entry.expectedWindowId >= 0 && handle.windowId != entry.expectedWindowId) {
            entries.remove(id)?.handle?.release()
            return ActionOutcome(ok = false)
        }

        return when (action) {
            NodeAction.FOCUS -> {
                if (!handle.isEnabled) return ActionOutcome(ok = false)
                if (handle.isFocused) return ActionOutcome(ok = true)
                val focused = handle.performFocus()
                val ok = focused || (handle.refresh() && handle.isFocused)
                ActionOutcome(ok = ok)
            }
            NodeAction.CLICK -> {
                if (!handle.isEnabled || !handle.isVisibleToUser) return ActionOutcome(ok = false)
                ActionOutcome(ok = handle.performClick())
            }
            NodeAction.FOCUS_AND_CLICK -> {
                if (!handle.isEnabled) return ActionOutcome(ok = false, focused = false)
                val focused = if (handle.isFocused) {
                    true
                } else if (handle.isFocusable) {
                    handle.performFocus() || (handle.refresh() && handle.isFocused)
                } else {
                    false
                }
                val clicked = handle.isVisibleToUser && handle.performClick()
                ActionOutcome(ok = clicked, focused = focused)
            }
            NodeAction.SET_PROGRESS -> {
                if (!handle.isEnabled || value == null || !value.isFinite()) return ActionOutcome(ok = false)
                ActionOutcome(ok = handle.performSetProgress(value))
            }
        }
    }

    @Synchronized
    fun invalidate() {
        releaseAllLocked()
    }

    @Synchronized
    fun clear() {
        releaseAllLocked()
    }

    @Synchronized
    fun size(): Int = entries.size

    private fun releaseAllLocked() {
        for (entry in entries.values) {
            entry.handle.release()
        }
        entries.clear()
        snapshotCreatedAtMs = 0L
    }

    companion object {
        const val DEFAULT_MAX_NODES = 500
        const val DEFAULT_SNAPSHOT_TTL_MS = 30_000L
    }
}
