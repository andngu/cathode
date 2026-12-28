package dev.cathode.bridge.model

import kotlinx.serialization.Serializable

@Serializable
data class TreeNodeDto(
    val id: String,
    val label: String,
    val role: String,
    val clickable: Boolean,
    val focusable: Boolean,
    val focused: Boolean,
    val visible: Boolean,
    val bounds: List<Int>,
    val range: List<Float>? = null,
)

@Serializable
data class ActionRequestDto(
    val id: String,
    val action: String,
    val value: Float? = null,
)

@Serializable
data class LaunchRequestDto(
    val target: String,
)

@Serializable
data class SeekRequestDto(
    val positionMs: Long,
)

@Serializable
data class PlaybackStateDto(
    val available: Boolean,
    val state: String = "idle",
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val title: String? = null,
    val packageName: String? = null,
)

@Serializable
data class ActionResponseDto(
    val ok: Boolean,
)

@Serializable
data class ScreenshotResponseDto(
    val data: String,
    val mimeType: String,
)

@Serializable
data class ErrorResponseDto(
    val error: String,
)

@Serializable
data class AccessibilityBridgeEvent(
    val type: String,
    val timestampMs: Long,
    val packageName: String? = null,
    val className: String? = null,
    val windowId: Int? = null,
    val text: String? = null,
    val contentDescription: String? = null,
)

enum class NodeAction(val wireName: String) {
    FOCUS("focus"),
    CLICK("click"),
    SET_PROGRESS("set_progress"),
    ;

    companion object {
        fun fromWire(value: String): NodeAction? = when (value) {
            FOCUS.wireName -> FOCUS
            CLICK.wireName -> CLICK
            SET_PROGRESS.wireName -> SET_PROGRESS
            else -> null
        }
    }
}
