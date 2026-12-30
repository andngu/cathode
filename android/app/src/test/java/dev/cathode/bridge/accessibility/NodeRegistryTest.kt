package dev.cathode.bridge.accessibility

import dev.cathode.bridge.model.NodeAction
import dev.cathode.bridge.model.TreeNodeDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeRegistryTest {

    private class FakeNodeHandle(
        override var windowId: Int = 10,
        override var isEnabled: Boolean = true,
        override var isFocused: Boolean = false,
        override var isFocusable: Boolean = true,
        override var isClickable: Boolean = true,
        override var isVisibleToUser: Boolean = true,
        var refreshResult: Boolean = true,
        var focusResult: Boolean = true,
        var clickResult: Boolean = true,
    ) : AccessibilityNodeHandle {
        var released = false
        var focusCalls = 0
        var clickCalls = 0

        override fun refresh(): Boolean = !released && refreshResult

        override fun performFocus(): Boolean {
            focusCalls += 1
            if (focusResult) isFocused = true
            return focusResult
        }

        override fun performClick(): Boolean {
            clickCalls += 1
            return clickResult
        }

        override fun release() {
            released = true
        }
    }

    private fun pending(handle: FakeNodeHandle, label: String = "Item", windowId: Int = handle.windowId) =
        PendingSnapshotNode(
            dtoWithoutId = TreeNodeDto(
                id = "",
                label = label,
                role = "button",
                clickable = handle.isClickable,
                focusable = handle.isFocusable,
                focused = handle.isFocused,
                visible = handle.isVisibleToUser,
                bounds = listOf(0, 0, 100, 50),
            ),
            handle = handle,
            expectedWindowId = windowId,
        )

    @Test
    fun enforcesMaxNodesAndReleasesExcessAndReplacedHandles() {
        val registry = NodeRegistry(maxNodes = 2)
        val h1 = FakeNodeHandle()
        val h2 = FakeNodeHandle()
        val h3 = FakeNodeHandle()

        val firstSnapshot = registry.replaceSnapshot(listOf(pending(h1), pending(h2), pending(h3)))
        assertEquals(2, firstSnapshot.size)
        assertEquals(2, registry.size())
        assertFalse(h1.released)
        assertFalse(h2.released)
        assertTrue("Excess handle beyond maxNodes must be released", h3.released)

        val h4 = FakeNodeHandle()
        val secondSnapshot = registry.replaceSnapshot(listOf(pending(h4)))
        assertEquals(1, secondSnapshot.size)
        assertTrue(h1.released)
        assertTrue(h2.released)
        assertFalse(h4.released)

        // Old snapshot IDs must be rejected.
        assertFalse(registry.performAction(firstSnapshot[0].id, NodeAction.CLICK))
        assertTrue(registry.performAction(secondSnapshot[0].id, NodeAction.CLICK))
        assertEquals(1, h4.clickCalls)
    }

    @Test
    fun rejectsStaleDetachedWindowShiftedAndExpiredNodes() {
        var now = 1_000L
        val registry = NodeRegistry(snapshotTtlMs = 5_000L, clockMs = { now })

        val detached = FakeNodeHandle(refreshResult = false)
        val shifted = FakeNodeHandle(windowId = 10)
        val expiring = FakeNodeHandle(windowId = 10)

        val snapshot = registry.replaceSnapshot(
            listOf(pending(detached), pending(shifted), pending(expiring)),
        )

        // Detached node (refresh == false) fails safely and is released.
        assertFalse(registry.performAction(snapshot[0].id, NodeAction.CLICK))
        assertTrue(detached.released)
        assertEquals(0, detached.clickCalls)

        // Window ID shift fails safely and is released.
        shifted.windowId = 99
        assertFalse(registry.performAction(snapshot[1].id, NodeAction.FOCUS))
        assertTrue(shifted.released)
        assertEquals(0, shifted.focusCalls)

        // Advance past TTL -> snapshot expires and releases remaining handles.
        now += 5_001L
        assertFalse(registry.performAction(snapshot[2].id, NodeAction.CLICK))
        assertTrue(expiring.released)
        assertEquals(0, registry.size())
    }

    @Test
    fun handlesFocusAndClickSafetyAndWindowInvalidation() {
        val registry = NodeRegistry()
        val alreadyFocused = FakeNodeHandle(isFocused = true)
        val invisible = FakeNodeHandle(isVisibleToUser = false)
        val disabled = FakeNodeHandle(isEnabled = false)

        val snapshot = registry.replaceSnapshot(
            listOf(pending(alreadyFocused), pending(invisible), pending(disabled)),
        )

        // Already focused returns true without failing on redundant ACTION_FOCUS.
        assertTrue(registry.performAction(snapshot[0].id, NodeAction.FOCUS))
        assertEquals(0, alreadyFocused.focusCalls)

        // Click refuses invisible or disabled nodes.
        assertFalse(registry.performAction(snapshot[1].id, NodeAction.CLICK))
        assertFalse(registry.performAction(snapshot[2].id, NodeAction.CLICK))
        assertFalse(registry.performAction(snapshot[2].id, NodeAction.FOCUS))

        // Invalidate releases everything immediately.
        registry.invalidate()
        assertTrue(alreadyFocused.released)
        assertTrue(invisible.released)
        assertTrue(disabled.released)
        assertFalse(registry.performAction(snapshot[0].id, NodeAction.FOCUS))
    }

    @Test
    fun focusAndClickReturnsAtomicOutcomeAndHandlesEdgeCases() {
        val registry = NodeRegistry()
        val happy = FakeNodeHandle(isFocused = false, isFocusable = true, focusResult = true, clickResult = true)
        val clickRejected = FakeNodeHandle(isFocused = false, isFocusable = true, focusResult = true, clickResult = false)
        val detached = FakeNodeHandle(refreshResult = false)
        val disabled = FakeNodeHandle(isEnabled = false)

        val snapshot = registry.replaceSnapshot(
            listOf(pending(happy), pending(clickRejected), pending(detached), pending(disabled)),
        )

        val okOutcome = registry.performActionDetailed(snapshot[0].id, NodeAction.FOCUS_AND_CLICK)
        assertEquals(ActionOutcome(ok = true, focused = true), okOutcome)
        assertEquals(1, happy.focusCalls)
        assertEquals(1, happy.clickCalls)

        val rejectedOutcome = registry.performActionDetailed(snapshot[1].id, NodeAction.FOCUS_AND_CLICK)
        assertEquals(ActionOutcome(ok = false, focused = true), rejectedOutcome)
        assertEquals(1, clickRejected.focusCalls)
        assertEquals(1, clickRejected.clickCalls)

        assertEquals(ActionOutcome(ok = false, focused = null), registry.performActionDetailed(snapshot[2].id, NodeAction.FOCUS_AND_CLICK))
        assertTrue(detached.released)

        assertEquals(ActionOutcome(ok = false, focused = false), registry.performActionDetailed(snapshot[3].id, NodeAction.FOCUS_AND_CLICK))
        assertEquals(0, disabled.focusCalls)
        assertEquals(0, disabled.clickCalls)
    }
}
