package eu.wohlben.qits.landing.pitch

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import androidx.compose.ui.geometry.Rect
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Integer pixel bounds `[left, right) x [top, bottom)` clamped within a window surface. */
data class PixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val isEmpty: Boolean get() = width <= 0 || height <= 0
}

/** Resolved light or dark color scheme at the time of capture. */
enum class PitchColorScheme(val wireValue: String) {
    LIGHT("light"),
    DARK("dark"),
}

/** Structured metadata describing a captured native Compose UI target. */
data class PitchCaptureMetadata(
    val targetId: String,
    val screen: String,
    val widthPx: Int,
    val heightPx: Int,
    val widthDp: Int,
    val heightDp: Int,
    val density: Float,
    val colorScheme: PitchColorScheme,
    val label: String? = null,
)

/** Cropped PNG image together with its structured capture metadata. */
data class CapturedPitchImage(
    val pngBytes: ByteArray,
    val metadata: PitchCaptureMetadata,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapturedPitchImage) return false
        return pngBytes.contentEquals(other.pngBytes) && metadata == other.metadata
    }

    override fun hashCode(): Int = 31 * pngBytes.contentHashCode() + metadata.hashCode()
}

/**
 * Computes the clamped integer pixel crop rectangle for [boundsInWindow] inside a window of
 * dimensions [windowWidth] x [windowHeight]. Returns `null` when the bounds are invalid, empty,
 * or completely outside the window.
 */
fun calculateCropRect(
    boundsInWindow: Rect,
    windowWidth: Int,
    windowHeight: Int,
): PixelRect? {
    if (windowWidth <= 0 || windowHeight <= 0) return null
    if (!boundsInWindow.left.isFinite() || !boundsInWindow.top.isFinite() ||
        !boundsInWindow.right.isFinite() || !boundsInWindow.bottom.isFinite()
    ) {
        return null
    }
    if (boundsInWindow.width <= 0f || boundsInWindow.height <= 0f) return null

    val left = floor(boundsInWindow.left).toInt().coerceIn(0, windowWidth)
    val top = floor(boundsInWindow.top).toInt().coerceIn(0, windowHeight)
    val right = ceil(boundsInWindow.right).toInt().coerceIn(0, windowWidth)
    val bottom = ceil(boundsInWindow.bottom).toInt().coerceIn(0, windowHeight)

    if (right <= left || bottom <= top) return null
    return PixelRect(left = left, top = top, right = right, bottom = bottom)
}

/** Returns the full-window crop rectangle for fallback captures, or `null` when window size is invalid. */
fun fullScreenCropRect(windowWidth: Int, windowHeight: Int): PixelRect? =
    if (windowWidth > 0 && windowHeight > 0) {
        PixelRect(left = 0, top = 0, right = windowWidth, bottom = windowHeight)
    } else {
        null
    }

/** Converts a positive pixel dimension to density-independent pixels (dp). */
fun pixelsToDp(px: Int, density: Float): Int {
    if (px <= 0) return 0
    return if (density.isFinite() && density > 0f) {
        (px / density).roundToInt().coerceAtLeast(1)
    } else {
        px
    }
}

/** Formats screen density cleanly in invariant English locale (e.g. `2.75`, `3.0`). */
fun formatDensity(density: Float): String {
    if (!density.isFinite() || density <= 0f) return "1.0"
    val formatted = String.format(Locale.US, "%.2f", density)
    return if (formatted.endsWith("0") && !formatted.endsWith(".0")) {
        formatted.dropLast(1)
    } else {
        formatted
    }
}

/** Captures a cropped PNG byte array from an Android [Window]. Injectable for deterministic UI tests. */
fun interface PitchWindowCapturer {
    suspend fun capture(window: Window, cropRect: PixelRect): Result<ByteArray>
}

/**
 * Hardware-accelerated [PixelCopy] capturer cropping directly to [PixelRect] from the live
 * activity [Window] surface and encoding the bitmap as PNG off the main thread.
 */
object PixelCopyWindowCapturer : PitchWindowCapturer {
    override suspend fun capture(window: Window, cropRect: PixelRect): Result<ByteArray> {
        if (cropRect.isEmpty) {
            return Result.failure(IllegalArgumentException("Target bounds are empty."))
        }
        val decor = window.decorView
        val clamped = calculateCropRect(
            boundsInWindow = Rect(
                left = cropRect.left.toFloat(),
                top = cropRect.top.toFloat(),
                right = cropRect.right.toFloat(),
                bottom = cropRect.bottom.toFloat(),
            ),
            windowWidth = decor.width,
            windowHeight = decor.height,
        ) ?: return Result.failure(IllegalArgumentException("Target is outside the visible window."))

        val bitmap = try {
            createBitmap(clamped.width, clamped.height, Bitmap.Config.ARGB_8888)
        } catch (e: IllegalArgumentException) {
            return Result.failure(e)
        } catch (e: OutOfMemoryError) {
            return Result.failure(IllegalStateException("Not enough memory to capture target.", e))
        }

        try {
            val copyResult = copyFromWindow(window, clamped, bitmap)
            if (copyResult != PixelCopy.SUCCESS) {
                return Result.failure(
                    IllegalStateException(pixelCopyErrorMessage(copyResult)),
                )
            }
            val pngBytes = withContext(Dispatchers.Default) {
                ByteArrayOutputStream().use { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                        throw IllegalStateException("Could not encode PNG image.")
                    }
                    out.toByteArray()
                }
            }
            if (pngBytes.isEmpty()) {
                return Result.failure(IllegalStateException("Captured PNG is empty."))
            }
            if (pngBytes.size > AgentImageClient.MAX_IMAGE_BYTES) {
                return Result.failure(IllegalStateException("Captured image exceeds the 20 MB limit."))
            }
            return Result.success(pngBytes)
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun copyFromWindow(
        window: Window,
        cropRect: PixelRect,
        dest: Bitmap,
    ): Int = suspendCancellableCoroutine { cont ->
        val srcRect = android.graphics.Rect(
            cropRect.left,
            cropRect.top,
            cropRect.right,
            cropRect.bottom,
        )
        try {
            PixelCopy.request(
                window,
                srcRect,
                dest,
                { result ->
                    if (cont.isActive) cont.resume(result)
                },
                Handler(Looper.getMainLooper()),
            )
        } catch (e: IllegalArgumentException) {
            if (cont.isActive) cont.resume(PixelCopy.ERROR_SOURCE_INVALID)
        } catch (e: IllegalStateException) {
            if (cont.isActive) cont.resume(PixelCopy.ERROR_SOURCE_NO_DATA)
        }
    }

    private fun pixelCopyErrorMessage(code: Int): String = when (code) {
        PixelCopy.ERROR_TIMEOUT -> "Screen capture timed out."
        PixelCopy.ERROR_SOURCE_NO_DATA -> "No screen content available to capture yet."
        PixelCopy.ERROR_SOURCE_INVALID -> "Window surface is not ready for capture."
        PixelCopy.ERROR_DESTINATION_INVALID -> "Capture destination is invalid."
        else -> "Screen capture failed (code $code)."
    }
}
