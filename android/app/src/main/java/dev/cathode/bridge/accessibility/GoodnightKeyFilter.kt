package dev.cathode.bridge.accessibility

import android.view.InputDevice
import android.view.KeyEvent

/**
 * Validation and physical-input classification rules for the opt-in Goodnight remote button.
 *
 * Kept free of non-constant Android framework calls so it can be exhaustively unit-tested on JVM.
 */
object GoodnightKeyPolicy {
    const val MIN_KEY_CODE = 1
    const val MAX_KEY_CODE = 1024

    val FORBIDDEN_POWER_KEY_CODES: Set<Int> = setOf(
        KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_TV_POWER,
        KeyEvent.KEYCODE_STB_POWER,
        KeyEvent.KEYCODE_AVR_POWER,
        KeyEvent.KEYCODE_SLEEP,
        KeyEvent.KEYCODE_WAKEUP,
        KeyEvent.KEYCODE_SOFT_SLEEP,
    )

    val FORBIDDEN_NAV_KEY_CODES: Set<Int> = setOf(
        KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_BACK,
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER,
    )

    // Lowercased names of known virtual/software input devices injected by Android or TV remote services.
    private val VIRTUAL_DEVICE_NAMES: Set<String> = setOf(
        "virtual",
        "virtual-remote",
        "virtual_remote",
        "virtual remote",
        "virtual-keyboard",
        "virtual_keyboard",
        "virtual keyboard",
        "virtual-search",
        "virtual_search",
        "virtual search",
        "atvremote",
        "atv_remote",
    )

    fun validateKeyCode(keyCode: Int): String? = when {
        keyCode < MIN_KEY_CODE || keyCode > MAX_KEY_CODE ->
            "Goodnight key code must be between $MIN_KEY_CODE and $MAX_KEY_CODE"
        keyCode in FORBIDDEN_POWER_KEY_CODES ->
            "Power, sleep, and wake keys cannot be used for Goodnight"
        keyCode in FORBIDDEN_NAV_KEY_CODES ->
            "Core navigation keys cannot be used for Goodnight"
        else -> null
    }

    fun isPhysicalInput(
        deviceId: Int,
        devicePresent: Boolean,
        deviceVirtual: Boolean,
        deviceName: String?,
        source: Int,
        flags: Int,
    ): Boolean {
        if (deviceId <= 0 || !devicePresent || deviceVirtual) return false
        if (source == InputDevice.SOURCE_UNKNOWN) return false
        if ((flags and KeyEvent.FLAG_SOFT_KEYBOARD) != 0) return false
        if ((flags and KeyEvent.FLAG_CANCELED) != 0) return false
        if ((flags and KeyEvent.FLAG_VIRTUAL_HARD_KEY) != 0) return false
        val normalizedName = deviceName?.trim()?.lowercase()
        if (normalizedName != null && normalizedName in VIRTUAL_DEVICE_NAMES) return false
        return true
    }
}

/**
 * Stateful filter for physical remote key events backing Nightly Cartographer.
 *
 * - Emits `remote.goodnight` (with no key content) for the configured non-power keycode and
 *   consumes that key press, its repeats, and its matching release.
 * - Emits `user.activity` (with no key content) for other initial physical remote keydowns while
 *   never consuming them.
 * - Ignores synthetic/virtual input and key repeats.
 * - Never swallows keys when disabled, unconfigured, when no event subscriber is connected, or
 *   when publishing fails.
 */
class GoodnightKeyFilter(
    private val publishEvent: (type: String) -> Boolean,
) {
    private var goodnightKeyCode: Int? = null
    private var swallowedDeviceId: Int? = null
    private var swallowedKeyCode: Int? = null

    @Synchronized
    fun setGoodnightKeyCode(keyCode: Int?) {
        val validated = keyCode?.takeIf { GoodnightKeyPolicy.validateKeyCode(it) == null }
        if (goodnightKeyCode != validated) {
            goodnightKeyCode = validated
            swallowedDeviceId = null
            swallowedKeyCode = null
        }
    }

    @Synchronized
    fun reset() {
        goodnightKeyCode = null
        swallowedDeviceId = null
        swallowedKeyCode = null
    }

    @Synchronized
    fun onKeyEvent(
        action: Int,
        keyCode: Int,
        repeatCount: Int,
        deviceId: Int,
        devicePresent: Boolean,
        deviceVirtual: Boolean,
        deviceName: String?,
        source: Int,
        flags: Int,
        hasSubscribers: Boolean,
    ): Boolean {
        // Consume repeats and matching release for a Goodnight press whose ACTION_DOWN was swallowed,
        // without emitting duplicate events or leaking orphaned events to the foreground app.
        if (swallowedKeyCode == keyCode && swallowedDeviceId == deviceId) {
            if (action == KeyEvent.ACTION_UP || (flags and KeyEvent.FLAG_CANCELED) != 0) {
                swallowedDeviceId = null
                swallowedKeyCode = null
                return true
            }
            if (action == KeyEvent.ACTION_DOWN) {
                if (repeatCount > 0) {
                    return true
                }
                // Prior ACTION_UP was dropped; clear stale state and handle this fresh press.
                swallowedDeviceId = null
                swallowedKeyCode = null
            }
        }

        val configuredKey = goodnightKeyCode ?: return false
        if (!hasSubscribers) return false
        if (action != KeyEvent.ACTION_DOWN || repeatCount != 0) return false
        if (
            !GoodnightKeyPolicy.isPhysicalInput(
                deviceId = deviceId,
                devicePresent = devicePresent,
                deviceVirtual = deviceVirtual,
                deviceName = deviceName,
                source = source,
                flags = flags,
            )
        ) {
            return false
        }

        if (keyCode == configuredKey) {
            val emitted = publishEvent(EventHub.TYPE_REMOTE_GOODNIGHT)
            if (emitted) {
                swallowedDeviceId = deviceId
                swallowedKeyCode = keyCode
            }
            return emitted
        }

        publishEvent(EventHub.TYPE_USER_ACTIVITY)
        return false
    }
}
