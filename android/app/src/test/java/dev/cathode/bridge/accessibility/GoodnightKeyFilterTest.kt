package dev.cathode.bridge.accessibility

import android.view.InputDevice
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoodnightKeyFilterTest {

    private val goodnightKey = KeyEvent.KEYCODE_PROG_BLUE
    private val physicalDeviceId = 7
    private val physicalSource = InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD

    @Test
    fun validatesNonPowerNonNavigationKeyCodes() {
        val forbidden = listOf(
            -1,
            0,
            GoodnightKeyPolicy.MAX_KEY_CODE + 1,
            KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_TV_POWER,
            KeyEvent.KEYCODE_STB_POWER,
            KeyEvent.KEYCODE_AVR_POWER,
            KeyEvent.KEYCODE_SLEEP,
            KeyEvent.KEYCODE_WAKEUP,
            KeyEvent.KEYCODE_SOFT_SLEEP,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
        )
        for (code in forbidden) {
            assertNotNull("Expected keyCode=$code to be rejected", GoodnightKeyPolicy.validateKeyCode(code))
        }

        val allowed = listOf(
            KeyEvent.KEYCODE_PROG_BLUE,
            KeyEvent.KEYCODE_PROG_RED,
            KeyEvent.KEYCODE_BOOKMARK,
            KeyEvent.KEYCODE_F12,
            KeyEvent.KEYCODE_BUTTON_1,
        )
        for (code in allowed) {
            assertNull("Expected keyCode=$code to be allowed", GoodnightKeyPolicy.validateKeyCode(code))
        }
    }

    @Test
    fun ignoresAndDoesNotSwallowWhenDisabledOrWithoutSubscribers() {
        val emitted = mutableListOf<String>()
        val filter = GoodnightKeyFilter { emitted.add(it); true }

        // Unconfigured / disabled
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey, hasSubscribers = true))
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, hasSubscribers = true))
        assertTrue(emitted.isEmpty())

        // Configured, but no subscribers connected
        filter.setGoodnightKeyCode(goodnightKey)
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey, hasSubscribers = false))
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_UP, goodnightKey, hasSubscribers = false))
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, hasSubscribers = false))
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun emitsGoodnightOnceAndSwallowsRepeatsAndRelease() {
        val emitted = mutableListOf<String>()
        val filter = GoodnightKeyFilter { emitted.add(it); true }
        filter.setGoodnightKeyCode(goodnightKey)

        // Initial press triggers remote.goodnight only (never user.activity) and is consumed.
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey, repeatCount = 0))
        // Held repeats are consumed without emitting duplicates.
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey, repeatCount = 1))
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey, repeatCount = 2))
        // Matching release is consumed even if subscriber disconnects mid-hold.
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_UP, goodnightKey, hasSubscribers = false))
        assertEquals(listOf(EventHub.TYPE_REMOTE_GOODNIGHT), emitted)

        // Subsequent fresh press triggers again cleanly.
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey, repeatCount = 0))
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_UP, goodnightKey))
        assertEquals(
            listOf(EventHub.TYPE_REMOTE_GOODNIGHT, EventHub.TYPE_REMOTE_GOODNIGHT),
            emitted,
        )
    }

    @Test
    fun recoversFromDroppedActionUpAndCanceledRelease() {
        val emitted = mutableListOf<String>()
        val filter = GoodnightKeyFilter { emitted.add(it); true }
        filter.setGoodnightKeyCode(goodnightKey)

        // Press without ACTION_UP, then a new press with repeatCount = 0.
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey, repeatCount = 0))
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey, repeatCount = 0))
        assertTrue(
            sendPhysical(
                filter,
                KeyEvent.ACTION_UP,
                goodnightKey,
                flags = KeyEvent.FLAG_CANCELED,
            ),
        )
        assertEquals(
            listOf(EventHub.TYPE_REMOTE_GOODNIGHT, EventHub.TYPE_REMOTE_GOODNIGHT),
            emitted,
        )

        // After canceled release, state is cleared.
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_UP, goodnightKey))
    }

    @Test
    fun emitsUserActivityForOtherPhysicalKeydownsWithoutSwallowing() {
        val emitted = mutableListOf<String>()
        val filter = GoodnightKeyFilter { emitted.add(it); true }
        filter.setGoodnightKeyCode(goodnightKey)

        assertFalse(sendPhysical(filter, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, repeatCount = 0))
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, repeatCount = 1))
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(listOf(EventHub.TYPE_USER_ACTIVITY), emitted)

        // Unrelated physical key pressed while Goodnight is held still emits user.activity and passes through.
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey, repeatCount = 0))
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, repeatCount = 0))
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_UP, goodnightKey))
        assertEquals(
            listOf(
                EventHub.TYPE_USER_ACTIVITY,
                EventHub.TYPE_REMOTE_GOODNIGHT,
                EventHub.TYPE_USER_ACTIVITY,
            ),
            emitted,
        )
    }

    @Test
    fun rejectsSyntheticAndVirtualInputsWithoutEmittingOrSwallowing() {
        val emitted = mutableListOf<String>()
        val filter = GoodnightKeyFilter { emitted.add(it); true }
        filter.setGoodnightKeyCode(goodnightKey)

        data class SyntheticCase(
            val label: String,
            val deviceId: Int = physicalDeviceId,
            val devicePresent: Boolean = true,
            val deviceVirtual: Boolean = false,
            val deviceName: String? = "Onn. Remote",
            val source: Int = physicalSource,
            val flags: Int = 0,
        )

        val cases = listOf(
            SyntheticCase("virtual keyboard id", deviceId = -1),
            SyntheticCase("unknown id", deviceId = 0),
            SyntheticCase("missing device", devicePresent = false),
            SyntheticCase("virtual flag", deviceVirtual = true),
            SyntheticCase("soft keyboard flag", flags = KeyEvent.FLAG_SOFT_KEYBOARD),
            SyntheticCase("canceled flag", flags = KeyEvent.FLAG_CANCELED),
            SyntheticCase("virtual hard key flag", flags = KeyEvent.FLAG_VIRTUAL_HARD_KEY),
            SyntheticCase("unknown source", source = InputDevice.SOURCE_UNKNOWN),
            SyntheticCase("virtual-remote name", deviceName = "virtual-remote"),
            SyntheticCase("Virtual-Search name", deviceName = "Virtual-Search"),
            SyntheticCase("atvremote name", deviceName = "AtvRemote"),
        )

        for (c in cases) {
            assertFalse(
                "Expected synthetic Goodnight ignored for ${c.label}",
                filter.onKeyEvent(
                    action = KeyEvent.ACTION_DOWN,
                    keyCode = goodnightKey,
                    repeatCount = 0,
                    deviceId = c.deviceId,
                    devicePresent = c.devicePresent,
                    deviceVirtual = c.deviceVirtual,
                    deviceName = c.deviceName,
                    source = c.source,
                    flags = c.flags,
                    hasSubscribers = true,
                ),
            )
            assertFalse(
                "Expected synthetic DPAD ignored for ${c.label}",
                filter.onKeyEvent(
                    action = KeyEvent.ACTION_DOWN,
                    keyCode = KeyEvent.KEYCODE_DPAD_DOWN,
                    repeatCount = 0,
                    deviceId = c.deviceId,
                    devicePresent = c.devicePresent,
                    deviceVirtual = c.deviceVirtual,
                    deviceName = c.deviceName,
                    source = c.source,
                    flags = c.flags,
                    hasSubscribers = true,
                ),
            )
        }
        assertTrue(emitted.isEmpty())

        // Real Bluetooth remote names are accepted.
        assertTrue(
            filter.onKeyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = goodnightKey,
                repeatCount = 0,
                deviceId = 9,
                devicePresent = true,
                deviceVirtual = false,
                deviceName = "Google TV Remote",
                source = physicalSource,
                flags = 0,
                hasSubscribers = true,
            ),
        )
        assertEquals(listOf(EventHub.TYPE_REMOTE_GOODNIGHT), emitted)
    }

    @Test
    fun doesNotSwallowWhenPublishFailsAndClearsStateOnReset() {
        var allowPublish = false
        val filter = GoodnightKeyFilter { allowPublish }
        filter.setGoodnightKeyCode(goodnightKey)

        assertFalse(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey))

        allowPublish = true
        assertTrue(sendPhysical(filter, KeyEvent.ACTION_DOWN, goodnightKey))
        filter.reset()
        assertFalse(sendPhysical(filter, KeyEvent.ACTION_UP, goodnightKey))
    }

    private fun sendPhysical(
        filter: GoodnightKeyFilter,
        action: Int,
        keyCode: Int,
        repeatCount: Int = 0,
        flags: Int = 0,
        hasSubscribers: Boolean = true,
    ): Boolean = filter.onKeyEvent(
        action = action,
        keyCode = keyCode,
        repeatCount = repeatCount,
        deviceId = physicalDeviceId,
        devicePresent = true,
        deviceVirtual = false,
        deviceName = "Onn. 4K Pro Remote",
        source = physicalSource,
        flags = flags,
        hasSubscribers = hasSubscribers,
    )
}
