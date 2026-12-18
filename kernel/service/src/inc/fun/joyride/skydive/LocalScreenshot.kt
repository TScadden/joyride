package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.util.Log
import android.view.Display
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Phase 3 screenshot capture for the vision fallback. Uses the
 * accessibility service's own takeScreenshot — the same trust boundary
 * as the tree, no MediaProjection consent, and it fails closed on
 * secure windows exactly like the tree does. The frame is scaled so
 * its short edge is 540 px (the scope's picture size) and JPEG-encoded
 * for the vision model; it is never stored or sent anywhere.
 */
internal object LocalScreenshot {
    data class Shot(val jpeg: ByteArray, val width: Int, val height: Int)

    private const val TAG = "Joyride"
    private const val SHORT_EDGE = 540

    suspend fun capture(ax: SkydiveWindows): Shot? =
        suspendCancellableCoroutine { continuation ->
            val executor = ax.mainExecutor
            try {
                ax.takeScreenshot(Display.DEFAULT_DISPLAY, executor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val shot = runCatching { convert(result) }
                                .onFailure { Log.w(TAG, "screenshot convert failed", it) }
                                .getOrNull()
                            if (continuation.isActive) continuation.resume(shot)
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "screenshot failed code=$errorCode")
                            if (continuation.isActive) continuation.resume(null)
                        }
                    })
            } catch (e: Exception) {
                Log.w(TAG, "screenshot threw", e)
                if (continuation.isActive) continuation.resume(null)
            }
        }

    private fun convert(result: AccessibilityService.ScreenshotResult): Shot? {
        val buffer = result.hardwareBuffer
        try {
            val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return null
            val software = hardware.copy(Bitmap.Config.ARGB_8888, false)
            hardware.recycle()
            if (software == null) return null
            val scale = SHORT_EDGE.toFloat() / minOf(software.width, software.height)
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(software,
                    (software.width * scale).toInt().coerceAtLeast(1),
                    (software.height * scale).toInt().coerceAtLeast(1), true)
            } else software
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            val shot = Shot(out.toByteArray(), scaled.width, scaled.height)
            if (scaled !== software) scaled.recycle()
            software.recycle()
            return shot
        } finally {
            buffer.close()
        }
    }
}
