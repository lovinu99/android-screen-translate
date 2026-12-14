package com.hdanh.gti.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hdanh.gti.bubble.BubbleBus
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot screen capture.
 *
 * Android 14+ makes a MediaProjection token single-use, so this service creates exactly one
 * virtual display, grabs one frame, tears everything down, and stops itself. The frame goes to
 * [CaptureBus] for translation; the service does not keep the projection alive.
 */
class CaptureService : Service() {

    companion object {
        private const val TAG = "GTI"
        private const val CHANNEL_ID = "gti-capture"
        private const val NOTIFICATION_ID = 41
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        /**
         * The consent dialog's scrim is still fading when the projection token arrives, so an
         * immediate grab bakes a grey tint into the frame. Let the system UI settle first.
         */
        private const val SETTLE_MS = 700L

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, CaptureService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("gti-capture").apply { start() }
    private val worker = Handler(thread.looper)
    private val finished = AtomicBoolean(false)

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        if (intent == null) {
            fail("service started without a projection token")
            return START_NOT_STICKY
        }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (data == null) {
            fail("projection consent data was missing")
            return START_NOT_STICKY
        }
        capture(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Screen translation",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Capturing screen")
            .setContentText("Translating the current screen")
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun capture(resultCode: Int, data: Intent) {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val created = try {
            manager.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            fail("getMediaProjection failed: $t")
            return
        }
        if (created == null) {
            fail("getMediaProjection returned null")
            return
        }
        projection = created

        created.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "capture: projection stopped by system")
            }
        }, worker)

        worker.postDelayed({ startVirtualDisplay(created) }, SETTLE_MS)
    }

    private fun startVirtualDisplay(created: MediaProjection) {
        if (created !== projection) {
            // The token was torn down while we were waiting.
            return
        }
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader?.setOnImageAvailableListener({ source ->
            val image = try {
                source.acquireLatestImage()
            } catch (t: Throwable) {
                null
            }
            if (image == null) return@setOnImageAvailableListener
            try {
                if (!finished.compareAndSet(false, true)) return@setOnImageAvailableListener
                Log.i(TAG, "capture: frame ${width}x$height")
                val bitmap = toBitmap(image, width, height)
                val bytes = ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.toByteArray()
                }
                bitmap.recycle()
                Log.i(TAG, "capture: encoded ${bytes.size} bytes")
                main.post {
                    // The frame is taken, so the bubble may come back immediately, still
                    // showing its loading state until the translation finishes.
                    BubbleBus.restore?.invoke(true)
                    CaptureBus.onFrame?.invoke(bytes, width, height)
                }
                teardown()
            } finally {
                image.close()
            }
        }, worker)

        display = created.createVirtualDisplay(
            "gti-capture",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader?.surface,
            null,
            worker
        )
        if (display == null) {
            fail("createVirtualDisplay returned null")
        }
    }

    private fun toBitmap(image: Image, width: Int, height: Int): Bitmap {
        val plane = image.planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val padding = rowStride - pixelStride * width
        val padded = Bitmap.createBitmap(
            width + padding / pixelStride,
            height,
            Bitmap.Config.ARGB_8888
        )
        padded.copyPixelsFromBuffer(plane.buffer)
        if (padding == 0) return padded
        val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
        padded.recycle()
        return cropped
    }

    private fun teardown() {
        try {
            display?.release()
        } catch (_: Throwable) {
        }
        display = null
        try {
            reader?.close()
        } catch (_: Throwable) {
        }
        reader = null
        try {
            projection?.stop()
        } catch (_: Throwable) {
        }
        projection = null
        stopSelf()
    }

    private fun fail(message: String) {
        Log.i(TAG, "capture: $message")
        main.post {
            BubbleBus.restore?.invoke(false)
            CaptureBus.onError?.invoke(message)
        }
        teardown()
    }

    override fun onDestroy() {
        teardown()
        thread.quitSafely()
        super.onDestroy()
    }
}
