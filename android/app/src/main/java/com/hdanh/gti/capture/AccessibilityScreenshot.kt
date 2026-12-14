package com.hdanh.gti.capture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityManager
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Minimal bridge to [ScreenshotAccessibilityService]'s screenshot capability.
 *
 * Returns the screenshot as PNG bytes, ready for the existing Rust image input path.
 * All errors are typed: either [ScreenshotException] with a framework error code, or the
 * original throwable if the HardwareBuffer could not be converted.
 */
object AccessibilityScreenshot {

    data class Shot(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val latencyMs: Long,
        val timestamp: Long,
        val mimeType: String = "image/jpeg"
    )

    class ScreenshotException(val code: Int) : Exception("screenshot failed: ${describe(code)}") {
        companion object {
            fun describe(code: Int): String = when (code) {
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "internal error"
                AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
                    "no accessibility access"
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
                    "interval too short"
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "invalid display"
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "invalid window"
                AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "secure window"
                else -> "unknown ($code)"
            }
        }
    }

    /** Single background thread: conversions are serial and never touch the main thread. */
    private val executor: Executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** True when the user has enabled this service in Settings. */
    fun isEnabled(context: Context): Boolean {
        if (!isSupported()) return false
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
        if (!manager.isEnabled) return false
        return manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any { info ->
            val serviceInfo = info.resolveInfo?.serviceInfo ?: return@any false
            serviceInfo.packageName == context.packageName &&
                serviceInfo.name == ScreenshotAccessibilityService::class.java.name
        }
    }

    /** True when the system has bound the service and it can serve requests right now. */
    fun isConnected(): Boolean =
        isSupported() && ScreenshotAccessibilityService.instance != null

    @RequiresApi(Build.VERSION_CODES.R)
    fun request(
        cropRect: Rect? = null,
        screenWidth: Int = 0,
        screenHeight: Int = 0,
        maxDimension: Int = 0,
        jpegQuality: Int = 85,
        callback: (Result<Shot>) -> Unit
    ) {
        val service = ScreenshotAccessibilityService.instance
        if (service == null) {
            callback(Result.failure(IllegalStateException("accessibility service not connected")))
            return
        }
        val started = System.currentTimeMillis()
        service.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            executor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val result = try {
                        convert(screenshot, started, cropRect, screenWidth, screenHeight, maxDimension, jpegQuality)
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                    main.post { callback(result) }
                }

                override fun onFailure(errorCode: Int) {
                    main.post { callback(Result.failure(ScreenshotException(errorCode))) }
                }
            }
        )
    }

    private fun convert(
        screenshot: AccessibilityService.ScreenshotResult,
        started: Long,
        cropRect: Rect?,
        screenWidth: Int,
        screenHeight: Int,
        maxDimension: Int,
        jpegQuality: Int
    ): Result<Shot> {
        val buffer = screenshot.hardwareBuffer
        try {
            val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                ?: return Result.failure(IllegalStateException("wrapHardwareBuffer returned null"))
            try {
                // The hardware bitmap cannot be compressed; copy it into a software bitmap.
                var working = hardware.copy(Bitmap.Config.ARGB_8888, false)
                    ?: return Result.failure(IllegalStateException("hardware bitmap copy failed"))
                try {
                    // Optional crop
                    if (cropRect != null) {
                        val sx = if (screenWidth > 0 && working.width != screenWidth) {
                            working.width.toFloat() / screenWidth
                        } else 1f
                        val sy = if (screenHeight > 0 && working.height != screenHeight) {
                            working.height.toFloat() / screenHeight
                        } else 1f
                        val left = (cropRect.left * sx).toInt().coerceIn(0, working.width - 1)
                        val top = (cropRect.top * sy).toInt().coerceIn(0, working.height - 1)
                        val right = (cropRect.right * sx).toInt().coerceIn(left + 1, working.width)
                        val bottom = (cropRect.bottom * sy).toInt().coerceIn(top + 1, working.height)
                        val cropped = Bitmap.createBitmap(working, left, top, right - left, bottom - top)
                        working.recycle()
                        working = cropped
                    }

                    // Optional downscale
                    if (maxDimension > 0) {
                        val longest = maxOf(working.width, working.height)
                        if (longest > maxDimension) {
                            val scale = maxDimension.toFloat() / longest
                            val dstW = (working.width * scale).roundToInt().coerceAtLeast(1)
                            val dstH = (working.height * scale).roundToInt().coerceAtLeast(1)
                            val scaled = Bitmap.createScaledBitmap(working, dstW, dstH, true)
                            if (scaled !== working) {
                                working.recycle()
                                working = scaled
                            }
                        }
                    }

                    // Compress
                    val out = ByteArrayOutputStream()
                    val mime: String
                    if (jpegQuality in 1..100) {
                        working.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                        mime = "image/jpeg"
                    } else {
                        working.compress(Bitmap.CompressFormat.PNG, 100, out)
                        mime = "image/png"
                    }
                    val latencyMs = System.currentTimeMillis() - started
                    return Result.success(
                        Shot(
                            bytes = out.toByteArray(),
                            width = working.width,
                            height = working.height,
                            latencyMs = latencyMs,
                            timestamp = screenshot.timestamp,
                            mimeType = mime
                        )
                    )
                } finally {
                    working.recycle()
                }
            } finally {
                hardware.recycle()
            }
        } finally {
            buffer.close()
        }
    }

    /**
     * Dismisses the notification shade so it does not appear in the subsequent screenshot.
     * API 31+: uses [AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE].
     * Below 31 returns false; the system collapses the shade on notification content click anyway.
     */
    fun dismissNotificationShade(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ScreenshotAccessibilityService.instance?.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
            ) ?: false
        }
        return false
    }
}
