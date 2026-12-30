package dev.cathode.bridge.model

import dev.cathode.bridge.launcher.LauncherCard
import kotlinx.serialization.SerialName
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
data class OverlayRequestDto(
    val visible: Boolean,
    val title: String? = null,
    val status: String? = null,
    val step: Int? = null,
    val total: Int? = null,
    val progress: Float? = null,
    val hint: String? = null,
    val ttlMs: Long? = null,
)

@Serializable
data class MirrorStartRequestDto(
    val codec: String? = "avc",
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 60,
)

@Serializable
data class MirrorTvStartRequestDto(
    val codec: String? = "avc",
    val width: Int = 1280,
    val height: Int = 720,
    val fps: Int = 60,
    @SerialName("bitrate_bps")
    val bitrateBps: Int = 8_000_000,
    val audio: Boolean = true,
)

@Serializable
data class MirrorStartResponseDto(
    val ok: Boolean,
    val port: Int? = null,
    val token: String? = null,
    val error: String? = null,
)

@Serializable
data class TapRequestDto(
    val x: Float,
    val y: Float,
)

@Serializable
data class TapResponseDto(
    val ok: Boolean,
    val error: String? = null,
)

@Serializable
data class AppInfoDto(
    val packageName: String,
    val label: String,
    val leanback: Boolean,
    val schemes: List<String> = emptyList(),
)

@Serializable
data class IntentRequestDto(
    val uri: String? = null,
    val packageName: String? = null,
    val action: String = "VIEW",
    val extras: Map<String, String> = emptyMap(),
    val dryRun: Boolean = false,
)

@Serializable
data class IntentResponseDto(
    val ok: Boolean,
    val resolvedPackage: String? = null,
    val resolvedActivity: String? = null,
    val candidates: List<String> = emptyList(),
    val error: String? = null,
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
    val focused: Boolean? = null,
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
    val media: LauncherCard? = null,
)

enum class NodeAction(val wireName: String) {
    FOCUS("focus"),
    CLICK("click"),
    FOCUS_AND_CLICK("focus_and_click"),
    SET_PROGRESS("set_progress"),
    ;

    companion object {
        fun fromWire(value: String): NodeAction? = when (value) {
            FOCUS.wireName -> FOCUS
            CLICK.wireName -> CLICK
            FOCUS_AND_CLICK.wireName -> FOCUS_AND_CLICK
            SET_PROGRESS.wireName -> SET_PROGRESS
            else -> null
        }
    }
}
