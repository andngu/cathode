package dev.cathode.bridge.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.util.Base64
import android.view.Display
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt

sealed interface ScreenshotOutcome {
    data class Success(
        val dataBase64: String,
        val mimeType: String,
    ) : ScreenshotOutcome

    data class RateLimited(val message: String) : ScreenshotOutcome
    data class Unavailable(val message: String) : ScreenshotOutcome
}

/**
 * Captures display screenshots via [AccessibilityService.takeScreenshot] (API 30+),
 * enforcing single-flight concurrency, immediate HardwareBuffer/Bitmap cleanup,
 * and proportional downscaling when `max_width` is requested.
 */
class ScreenshotCapturer(
    private val service: AccessibilityService,
    private val callbackExecutor: Executor,
) {
    private val captureMutex = Mutex()

    suspend fun capture(maxWidth: Int?): ScreenshotOutcome {
        return captureMutex.withLock {
            val result = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
                captureSingle(maxWidth)
            }
            result ?: ScreenshotOutcome.Unavailable("Screenshot capture timed out")
        }
    }

    private suspend fun captureSingle(maxWidth: Int?): ScreenshotOutcome =
        suspendCancellableCoroutine { cont: CancellableContinuation<ScreenshotOutcome> ->
            try {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    callbackExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            val outcome = encodeScreenshot(screenshot, maxWidth)
                            if (cont.isActive) cont.resume(outcome)
                        }

                        override fun onFailure(errorCode: Int) {
                            val outcome = when (errorCode) {
                                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
                                    ScreenshotOutcome.RateLimited(
                                        "Android accessibility screenshot rate limit exceeded; retry after ~1s",
                                    )
                                AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
                                    ScreenshotOutcome.Unavailable(
                                        "Accessibility service lacks screenshot permission (canTakeScreenshot)",
                                    )
                                AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY ->
                                    ScreenshotOutcome.Unavailable("Invalid display for screenshot")
                                AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW ->
                                    ScreenshotOutcome.Unavailable("Current window cannot be captured (possibly FLAG_SECURE / DRM)")
                                else ->
                                    ScreenshotOutcome.Unavailable("Screenshot failed with error code $errorCode")
                            }
                            if (cont.isActive) cont.resume(outcome)
                        }
                    },
                )
            } catch (e: Exception) {
                if (cont.isActive) {
                    cont.resume(ScreenshotOutcome.Unavailable("Screenshot exception: ${e.message ?: "unknown"}"))
                }
            }
        }

    private fun encodeScreenshot(
        screenshot: AccessibilityService.ScreenshotResult,
        maxWidth: Int?,
    ): ScreenshotOutcome {
        val hardwareBuffer = screenshot.hardwareBuffer
        var hardwareBitmap: Bitmap? = null
        var softwareBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null

        return try {
            hardwareBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                ?: return ScreenshotOutcome.Unavailable("Failed to wrap screenshot hardware buffer")

            softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: return ScreenshotOutcome.Unavailable("Failed to copy screenshot to software bitmap")

            hardwareBitmap.recycle()
            hardwareBitmap = null

            val targetBitmap = if (maxWidth != null && softwareBitmap.width > maxWidth) {
                val (targetW, targetH) = computeScaledDimensions(
                    width = softwareBitmap.width,
                    height = softwareBitmap.height,
                    maxWidth = maxWidth,
                )
                scaledBitmap = Bitmap.createScaledBitmap(softwareBitmap, targetW, targetH, true)
                softwareBitmap.recycle()
                softwareBitmap = null
                scaledBitmap
            } else {
                softwareBitmap
            }

            val output = ExposedByteArrayOutputStream(64 * 1024)
            val compressed = targetBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            if (!compressed) {
                return ScreenshotOutcome.Unavailable("Failed to JPEG-encode screenshot")
            }

            val base64 = Base64.encodeToString(output.rawBuffer(), 0, output.size(), Base64.NO_WRAP)
            ScreenshotOutcome.Success(
                dataBase64 = base64,
                mimeType = MIME_TYPE_JPEG,
            )
        } catch (e: Exception) {
            ScreenshotOutcome.Unavailable("Failed to process screenshot: ${e.message ?: "unknown"}")
        } finally {
            scaledBitmap?.let { if (!it.isRecycled) it.recycle() }
            softwareBitmap?.let { if (!it.isRecycled) it.recycle() }
            hardwareBitmap?.let { if (!it.isRecycled) it.recycle() }
            try {
                hardwareBuffer.close()
            } catch (_: Exception) {
                // Ignore double close.
            }
        }
    }

    companion object {
        const val MAX_ALLOWED_WIDTH = 3840
        const val JPEG_QUALITY = 80
        const val MIME_TYPE_JPEG = "image/jpeg"
        private const val CAPTURE_TIMEOUT_MS = 5_000L

        fun computeScaledDimensions(width: Int, height: Int, maxWidth: Int): Pair<Int, Int> {
            if (width <= 0 || height <= 0 || maxWidth <= 0 || width <= maxWidth) {
                return width to height
            }
            val scale = maxWidth.toDouble() / width.toDouble()
            val targetHeight = max(1, (height * scale).roundToInt())
            return maxWidth to targetHeight
        }
    }

    private class ExposedByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
        fun rawBuffer(): ByteArray = buf
    }
}
