package com.hdanh.gti.bubble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.hdanh.gti.R
import com.hdanh.gti.capture.AccessibilityScreenshot
import com.hdanh.gti.capture.CaptureBus
import com.hdanh.gti.capture.RegionSelectorOverlay
import com.hdanh.gti.capture.ResultOverlay
import com.hdanh.gti.engine.WebViewTranslator
import com.hdanh.gti.settings.AppSettings
import com.hdanh.gti.ui.BubbleState
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Floating "translate this screen" bubble.
 *
 * A `TYPE_APPLICATION_OVERLAY` circle the user can drag and tap. On tap it hides itself (it must
 * not be part of the screenshot) and starts a capture via accessibility screenshot (API 30+)
 * or falls back to MediaProjection CaptureActivity (API < 30).
 *
 * Two modes controlled by AppSettings:
 * - MODE_BUBBLE (default): shows the floating bubble overlay.
 * - MODE_NOTIFICATION: runs as a foreground service with an ongoing notification; tapping the
 *   notification action triggers a capture without a bubble.
 *
 * The service also hosts the translation engine: an offscreen 1×1 WebView plus the result overlay.
 */
class BubbleService : Service() {

    companion object {
        private const val TAG = "GTI"
        private const val RESTORE_TIMEOUT_MS = 60_000L
        const val ACTION_TRANSLATE = "com.hdanh.gti.action.TRANSLATE"
        const val ACTION_STOP = "com.hdanh.gti.action.STOP"
        private const val NOTIFICATION_ID = 42
        private const val CHANNEL_ID = "gti-quick"

        @Volatile
        private var runningInstance: BubbleService? = null

        fun start(context: Context) {
            val mode = AppSettings.mode(context)
            if (mode == AppSettings.MODE_NOTIFICATION) {
                ContextCompat.startForegroundService(context, Intent(context, BubbleService::class.java))
            } else {
                context.startService(Intent(context, BubbleService::class.java))
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BubbleService::class.java))
        }

        /**
         * Reconciles UI active state with the actual service and overlay window when returning
         * to the app. Prevents the toggle from staying green when the bubble is missing.
         */
        fun reconcile(context: Context) {
            val instance = runningInstance
            if (instance == null) {
                BubbleState.setActive(false)
                return
            }
            instance.reconcileNow()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private var bubble: View? = null
    private var bubbleIcon: ImageView? = null
    private var bubbleProgress: android.widget.ProgressBar? = null
    private var params: WindowManager.LayoutParams? = null

    /** Bottom drag-to-close "×" overlay shown only while the bubble is being dragged. */
    private var dismissTarget: View? = null
    private var dismissCircle: View? = null
    private var dismissCircleBg: GradientDrawable? = null
    private var dismissArmed = false

    /** Last bubble position, kept across hide/show so the bubble does not jump after a tap. */
    private var lastX: Int? = null
    private var lastY: Int? = null

    /** Current mode for the lifetime of this service instance. */
    private lateinit var mode: String

    /** True from the moment a capture is triggered until the translation has an outcome. */
    private var busy = false

    private var web: WebView? = null
    private var engine: WebViewTranslator? = null
    private var overlay: ResultOverlay? = null

    /** Region selection overlay for region capture mode. */
    private var regionSelector: RegionSelectorOverlay? = null
    /** Pending region rect in physical screen coordinates while a region capture is in flight. */
    private var pendingRegion: Rect? = null
    /** True while waiting for the notification shade to collapse before showing the selector. */
    private var awaitingSelector = false
    /** Executor for bitmap cropping off the main thread. */
    private val cropExecutor = Executors.newSingleThreadExecutor()

    /** Cached source/target language codes currently opened in the engine. */
    private var engineSource = AppSettings.DEFAULT_SOURCE_LANG
    private var engineTarget = AppSettings.DEFAULT_TARGET_LANG

    private val restoreRunnable = Runnable {
        if (!show()) {
            stopSelf()
        }
    }

    /** Safety net: if no capture ever reports back, the bubble must not stay busy forever. */
    private val timeoutRunnable = Runnable {
        pendingRegion = null
        setBusy(false)
        if (!show()) {
            stopSelf()
        }
    }

    private val restoreHook: (Boolean) -> Unit = { keepBusy ->
        if (!keepBusy) {
            pendingRegion = null
            setBusy(false)
        }
        main.post(restoreRunnable)
    }

    private val frameHandler: (ByteArray, Int, Int) -> Unit = { bytes, _, _ ->
        main.post { translate(bytes) }
    }

    private val errorHandler: (String) -> Unit = { message ->
        main.post {
            pendingRegion = null
            setBusy(false)
            if (!show()) {
                stopSelf()
            }
            overlay?.showMessage("Capture failed: $message")
        }
    }

    /** Listener for live bubble size/alpha changes. */
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runningInstance = this
        mode = AppSettings.mode(this)
        windowManager = getSystemService(WindowManager::class.java)
        BubbleBus.restore = restoreHook

        regionSelector = RegionSelectorOverlay(this)
        overlay = ResultOverlay(this)
        CaptureBus.onFrame = frameHandler
        CaptureBus.onError = errorHandler

        prepareEngine()

        if (mode == AppSettings.MODE_NOTIFICATION) {
            createNotificationChannel()
            startForegroundWithNotification()
            BubbleState.setActive(true)
        } else {
            if (show()) {
                BubbleState.setActive(true)
            } else {
                Log.i(TAG, "bubble: initial show failed, stopping service")
                BubbleState.setActive(false)
                stopSelf()
                return
            }
        }

        // Live update for bubble size, alpha, and engine languages
        prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == AppSettings.KEY_BUBBLE_SIZE_DP || key == AppSettings.KEY_BUBBLE_ALPHA) {
                main.post { updateBubbleAppearance() }
            } else if (key == AppSettings.KEY_SOURCE_LANG || key == AppSettings.KEY_TARGET_LANG) {
                main.post { syncEngineLanguage(force = false) }
            }
        }
        AppSettings.prefs(this).registerOnSharedPreferenceChangeListener(prefsListener!!)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
            }
            ACTION_TRANSLATE -> {
                if (mode == AppSettings.MODE_NOTIFICATION) {
                    triggerFromNotification()
                }
            }
            else -> {
                val desiredMode = AppSettings.mode(this)
                if (desiredMode != mode) {
                    applyMode(desiredMode)
                } else if (mode == AppSettings.MODE_NOTIFICATION) {
                    startForegroundWithNotification()
                    BubbleState.setActive(true)
                } else {
                    reconcileNow()
                }
            }
        }
        return START_STICKY
    }

    private fun applyMode(newMode: String) {
        if (mode == AppSettings.MODE_BUBBLE) {
            hide()
        } else if (mode == AppSettings.MODE_NOTIFICATION) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        regionSelector?.dismiss()
        pendingRegion = null
        awaitingSelector = false
        mode = newMode
        if (mode == AppSettings.MODE_NOTIFICATION) {
            createNotificationChannel()
            startForegroundWithNotification()
            BubbleState.setActive(true)
        } else {
            if (show()) {
                BubbleState.setActive(true)
            } else {
                Log.i(TAG, "bubble: switch to bubble mode failed, stopping service")
                BubbleState.setActive(false)
                stopSelf()
                return
            }
        }
        Log.i(TAG, "bubble: switched mode to $mode")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        clampCurrentBubble()
    }

    private fun reconcileNow() {
        main.post {
            if (runningInstance !== this) return@post
            if (!Settings.canDrawOverlays(this)) {
                Log.i(TAG, "bubble: overlay permission missing, stopping service")
                stopSelf()
                return@post
            }
            if (mode == AppSettings.MODE_BUBBLE && !busy && regionSelector?.isShowing != true) {
                val current = bubble
                if (current == null || !current.isAttachedToWindow) {
                    if (current != null) {
                        bubble = null
                        bubbleIcon = null
                        bubbleProgress = null
                        params = null
                    }
                    if (!show()) {
                        Log.i(TAG, "bubble: reconcile could not restore bubble, stopping service")
                        stopSelf()
                        return@post
                    }
                } else {
                    clampCurrentBubble()
                }
            }
            BubbleState.setActive(true)
        }
    }

    override fun onDestroy() {
        if (runningInstance === this) runningInstance = null
        BubbleState.setActive(false)
        BubbleBus.restore = null
        main.removeCallbacks(restoreRunnable)
        main.removeCallbacks(timeoutRunnable)
        if (CaptureBus.onFrame === frameHandler) CaptureBus.onFrame = null
        if (CaptureBus.onError === errorHandler) CaptureBus.onError = null
        overlay?.dismiss()
        releaseEngine()
        hideDismissTarget()
        hide()

        regionSelector?.dismiss()
        regionSelector = null
        pendingRegion = null
        awaitingSelector = false
        cropExecutor.shutdownNow()

        prefsListener?.let {
            AppSettings.prefs(this).unregisterOnSharedPreferenceChangeListener(it)
            prefsListener = null
        }

        if (mode == AppSettings.MODE_NOTIFICATION) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ engine

    private fun prepareEngine() {
        val density = resources.displayMetrics.density
        val view = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView?, url: String?) {
                    Log.i(TAG, "bubble: engine page finished $url")
                    engine?.onPageFinished(url)
                }
            }
        }

        // A 1×1 non-interactive window keeps the WebView attached and alive without being
        // visible. It is never resized or hidden, so the bubble hiding cannot disturb it.
        val layout = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

        try {
            windowManager.addView(view, layout)
            web = view
            engineSource = AppSettings.sourceLanguage(this)
            engineTarget = AppSettings.targetLanguage(this)
            engine = WebViewTranslator(view).also { it.open(engineSource, engineTarget) }
            Log.i(TAG, "bubble: engine attached -> $engineSource -> $engineTarget")
        } catch (t: Throwable) {
            Log.i(TAG, "bubble: cannot attach engine: $t")
        }
    }

    private fun releaseEngine() {
        val view = web
        web = null
        engine?.shutdown()
        engine = null
        if (view != null) {
            try {
                windowManager.removeViewImmediate(view)
            } catch (_: Throwable) {
            }
            view.destroy()
        }
    }

    /** Syncs the translation engine with the current language settings.
     *  If busy and not forced, defers the sync until the next translation. */
    private fun syncEngineLanguage(force: Boolean) {
        val src = AppSettings.sourceLanguage(this)
        val tgt = AppSettings.targetLanguage(this)
        if (src == engineSource && tgt == engineTarget) return
        if (busy && !force) return
        engineSource = src
        engineTarget = tgt
        engine?.open(src, tgt)
        Log.i(TAG, "bubble: language -> $src -> $tgt")
    }

    private fun translate(bytes: ByteArray) {
        val region = pendingRegion
        pendingRegion = null
        val (screenW, screenH) = screenSize()
        val maxDim = AppSettings.maxImageDimension(this)

        cropExecutor.execute {
            try {
                val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (full == null) {
                    main.post { setBusy(false); overlay?.showMessage("Could not decode screenshot") }
                    return@execute
                }

                var working = full
                try {
                    if (region != null) {
                        val sx = if (screenW > 0 && working.width != screenW) {
                            working.width.toFloat() / screenW
                        } else 1f
                        val sy = if (screenH > 0 && working.height != screenH) {
                            working.height.toFloat() / screenH
                        } else 1f
                        val left = (region.left * sx).toInt().coerceIn(0, working.width - 1)
                        val top = (region.top * sy).toInt().coerceIn(0, working.height - 1)
                        val right = (region.right * sx).toInt().coerceIn(left + 1, working.width)
                        val bottom = (region.bottom * sy).toInt().coerceIn(top + 1, working.height)
                        val cropped = Bitmap.createBitmap(working, left, top, right - left, bottom - top)
                        working.recycle()
                        working = cropped
                    }

                    if (maxDim > 0) {
                        val longestEdge = maxOf(working.width, working.height)
                        if (longestEdge > maxDim) {
                            val scale = maxDim.toFloat() / longestEdge
                            val dstW = (working.width * scale).roundToInt().coerceAtLeast(1)
                            val dstH = (working.height * scale).roundToInt().coerceAtLeast(1)
                            val downscaled = Bitmap.createScaledBitmap(working, dstW, dstH, true)
                            if (downscaled !== working) {
                                working.recycle()
                                working = downscaled
                            }
                        }
                    }

                    val baos = ByteArrayOutputStream()
                    working.compress(Bitmap.CompressFormat.JPEG, AppSettings.JPEG_QUALITY, baos)
                    val encodedBytes = baos.toByteArray()
                    main.post { translateImageBytes(encodedBytes, "image/jpeg", region) }
                } finally {
                    working.recycle()
                }
            } catch (e: Throwable) {
                Log.e(TAG, "bubble: translate crop/downscale failed", e)
                main.post { setBusy(false); overlay?.showMessage("Could not process image") }
            }
        }
    }

    private fun translateImageBytes(imageBytes: ByteArray, mime: String, region: Rect?) {
        val engine = engine ?: run {
            setBusy(false)
            overlay?.showMessage("Translation engine unavailable")
            return
        }
        syncEngineLanguage(force = true)
        engine.warmUp { ready ->
            if (!ready) {
                setBusy(false)
                overlay?.showMessage("Translate page is not ready")
                return@warmUp
            }
            engine.translate(imageBytes, mime) { outcome ->
                setBusy(false)
                when (outcome) {
                    is WebViewTranslator.Outcome.Success -> {
                        val image = outcome.image
                        Log.i(
                            TAG,
                            "bubble: translated bytes=${image.imageBytes.size} " +
                                "mime=${image.mimeType} ocr=${image.originalText.length} " +
                                "tr=${image.translatedText.length} src=${image.sourceLanguage}"
                        )
                        val bitmap = BitmapFactory.decodeByteArray(
                            image.imageBytes,
                            0,
                            image.imageBytes.size
                        )
                        if (bitmap == null) {
                            overlay?.showMessage("Result image could not be decoded")
                        } else {
                            val shown = if (region != null) {
                                overlay?.showRegionImage(bitmap, region)
                            } else {
                                overlay?.showImage(bitmap)
                            }
                            if (shown != true) {
                                bitmap.recycle()
                            }
                        }
                    }
                    is WebViewTranslator.Outcome.Rejected -> {
                        Log.i(TAG, "bubble: rejected ${outcome.error::class.simpleName}: ${outcome.error.message}")
                        overlay?.showMessage("Could not translate this screen")
                    }
                    is WebViewTranslator.Outcome.Transport -> {
                        Log.i(TAG, "bubble: transport ${outcome.message}")
                        overlay?.showMessage("Translation unavailable: ${outcome.message}")
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ bubble / notification

    private fun screenSize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        val metrics = resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun show(): Boolean {
        main.removeCallbacks(restoreRunnable)
        main.removeCallbacks(timeoutRunnable)

        // In notification mode there is no bubble. Busy is owned by the translation outcome
        // (restoreHook(true) arrives while the translation is still running), so only refresh.
        if (mode == AppSettings.MODE_NOTIFICATION) {
            refreshNotificationIfNeeded()
            return true
        }

        if (!Settings.canDrawOverlays(this)) {
            Log.i(TAG, "bubble: cannot show without overlay permission")
            return false
        }

        val existing = bubble
        if (existing != null) {
            if (existing.isAttachedToWindow) {
                applyBusy()
                clampCurrentBubble()
                return true
            }
            bubble = null
            bubbleIcon = null
            bubbleProgress = null
            params = null
        }

        val density = resources.displayMetrics.density
        val sizeDp = AppSettings.bubbleSizeDp(this)
        val size = (sizeDp * density).toInt()
        val alpha = AppSettings.bubbleAlpha(this)
        val (screenW, screenH) = screenSize()

        val container = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            this.alpha = alpha
        }
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_bubble_translate)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val progress = android.widget.ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleSmall
        ).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            visibility = View.GONE
        }
        container.addView(
            icon,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val progressSize = (size * 0.55f).toInt()
        container.addView(
            progress,
            android.widget.FrameLayout.LayoutParams(
                progressSize,
                progressSize,
                Gravity.CENTER
            )
        )

        // Remember last position if available, else default to right edge, y = screenH/3
        val startX = lastX ?: (screenW - size - (8 * density).toInt())
        val startY = lastY ?: (screenH / 3)

        val layout = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX.coerceIn(0, (screenW - size).coerceAtLeast(0))
            y = startY.coerceIn(0, (screenH - size).coerceAtLeast(0))
        }

        container.setOnTouchListener(DragOrTap(container))
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                if (bubble === v) {
                    // Detached externally rather than via hide(). Clear stale refs so we never
                    // leave the toggle green with no visible bubble.
                    Log.i(TAG, "bubble: view detached unexpectedly")
                    bubble = null
                    bubbleIcon = null
                    bubbleProgress = null
                    params = null
                    hideDismissTarget()
                    if (!Settings.canDrawOverlays(this@BubbleService)) {
                        stopSelf()
                    }
                }
            }
        })
        return try {
            windowManager.addView(container, layout)
            bubble = container
            bubbleIcon = icon
            bubbleProgress = progress
            params = layout
            applyBusy()
            Log.i(TAG, "bubble: shown at ${layout.x},${layout.y} size=$size alpha=$alpha busy=$busy")
            true
        } catch (t: Throwable) {
            Log.i(TAG, "bubble: cannot add view: $t")
            false
        }
    }

    private fun hide() {
        hideDismissTarget()
        val view = bubble ?: return
        params?.let {
            lastX = it.x
            lastY = it.y
        }
        bubble = null
        bubbleIcon = null
        bubbleProgress = null
        params = null
        main.removeCallbacks(restoreRunnable)
        main.removeCallbacks(timeoutRunnable)
        try {
            windowManager.removeViewImmediate(view)
        } catch (_: Throwable) {
        }
    }

    private fun clampCurrentBubble() {
        val view = bubble ?: return
        val layout = params ?: return
        if (!view.isAttachedToWindow) return
        clamp(layout, layout.width)
        lastX = layout.x
        lastY = layout.y
        try {
            windowManager.updateViewLayout(view, layout)
        } catch (_: Throwable) {
        }
    }

    /** Reflect [busy] on the bubble: spinner instead of the glyph while translating. */
    private fun applyBusy() {
        bubbleProgress?.visibility = if (busy) View.VISIBLE else View.GONE
        bubbleIcon?.alpha = if (busy) 0.25f else 1f
    }

    /** Central busy setter that also refreshes the notification in notification mode. */
    private fun setBusy(value: Boolean) {
        busy = value
        applyBusy()
        refreshNotificationIfNeeded()
    }

    private fun onTapped() {
        if (busy || regionSelector?.isShowing == true) {
            Log.i(TAG, "bubble: busy or selector showing, tap ignored")
            return
        }

        val isRegion = AppSettings.captureScope(this) == AppSettings.SCOPE_REGION

        if (!AccessibilityScreenshot.isConnected() && AccessibilityScreenshot.isSupported()) {
            // API 30+ but service not enabled: guide the user once, do not start selector.
            try {
                Toast.makeText(
                    this,
                    "Enable screenshot access for Dịch Nhanh once",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(
                    Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (t: Throwable) {
                Log.i(TAG, "bubble: cannot open accessibility settings: $t")
            }
            return
        }

        if (!isRegion) {
            // Full screen capture - existing flow
            setBusy(true)
            hide()
            overlay?.dismiss()
            main.postDelayed(timeoutRunnable, RESTORE_TIMEOUT_MS)

            if (AccessibilityScreenshot.isConnected()) {
                main.postDelayed({ captureWithAccessibility() }, 150)
                Log.i(TAG, "bubble: accessibility capture")
                return
            }

            // API < 30: fall back to MediaProjection CaptureActivity.
            try {
                startActivity(
                    Intent(this, CaptureActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                        .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
                Log.i(TAG, "bubble: capture activity started")
            } catch (t: Throwable) {
                Log.i(TAG, "bubble: cannot start capture activity: $t")
                setBusy(false)
                show()
            }
            return
        }

        // Region capture
        hide()
        overlay?.dismiss()
        val showed = regionSelector?.show(
            onSelected = { rect -> startCaptureForRegion(rect) },
            onCancel = { show() }
        ) ?: false
        if (!showed) {
            show()
        }
    }

    private fun captureWithAccessibility() {
        // Capture and clear the pending region before requesting the screenshot
        val region = pendingRegion
        pendingRegion = null

        val (screenW, screenH) = screenSize()
        val maxDim = AppSettings.maxImageDimension(this)
        AccessibilityScreenshot.request(
            cropRect = region,
            screenWidth = screenW,
            screenHeight = screenH,
            maxDimension = maxDim,
            jpegQuality = AppSettings.JPEG_QUALITY
        ) { result ->
            restoreHook.invoke(true)
            result.fold(
                onSuccess = { shot ->
                    Log.i(TAG, "bubble: a11y shot ${shot.width}x${shot.height} ${shot.bytes.size}B ${shot.mimeType} ${shot.latencyMs}ms")
                    translateImageBytes(shot.bytes, shot.mimeType, region)
                },
                onFailure = { error ->
                    val code = (error as? AccessibilityScreenshot.ScreenshotException)?.code
                    Log.i(TAG, "bubble: a11y failed code=$code ${error.message}")
                    pendingRegion = null
                    setBusy(false)
                    overlay?.showMessage("Screenshot failed: ${error.message}")
                }
            )
        }
    }

    /** Starts a region capture after the user selects a region. */
    private fun startCaptureForRegion(rect: Rect) {
        pendingRegion = rect
        setBusy(true)
        main.postDelayed(timeoutRunnable, RESTORE_TIMEOUT_MS)

        if (AccessibilityScreenshot.isConnected()) {
            main.postDelayed({ captureWithAccessibility() }, 150)
            Log.i(TAG, "bubble: region accessibility capture")
            return
        }

        // API < 30: fall back to MediaProjection CaptureActivity.
        try {
            startActivity(
                Intent(this, CaptureActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                    .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
            Log.i(TAG, "bubble: region capture activity started")
        } catch (t: Throwable) {
            Log.i(TAG, "bubble: cannot start capture activity: $t")
            pendingRegion = null
            setBusy(false)
            show()
        }
    }

    // -------------------------- notification mode path --------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Quick translate",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                description = "Ongoing notification to trigger screen translation"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotification() {
        val translateIntent = Intent(this, BubbleService::class.java).setAction(ACTION_TRANSLATE)
        val translatePending = PendingIntent.getService(
            this, 1, translateIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, BubbleService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 2, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val action = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Turn off",
            stopPending
        ).build()

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_translate)
            .setContentTitle("Tap to translate screen")
            .setContentText("Dịch Nhanh · pull down and tap")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(translatePending)
            .addAction(action)
            .build()

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
    }

    private fun refreshNotificationIfNeeded() {
        if (mode != AppSettings.MODE_NOTIFICATION) return

        val text = if (busy) "Translating…" else "Dịch Nhanh · pull down and tap"
        val translateIntent = Intent(this, BubbleService::class.java).setAction(ACTION_TRANSLATE)
        val translatePending = PendingIntent.getService(
            this, 1, translateIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, BubbleService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 2, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val action = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Turn off",
            stopPending
        ).build()

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_translate)
            .setContentTitle("Tap to translate screen")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(translatePending)
            .addAction(action)
            .build()

        val manager = getSystemService(NotificationManager::class.java)
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
        }
    }

    private fun triggerFromNotification() {
        if (busy || awaitingSelector || regionSelector?.isShowing == true) return

        val isRegion = AppSettings.captureScope(this) == AppSettings.SCOPE_REGION

        if (!AccessibilityScreenshot.isConnected() && AccessibilityScreenshot.isSupported()) {
            setBusy(false)
            overlay?.showMessage("Enable screenshot access in Dịch Nhanh first")
            return
        }

        if (!isRegion) {
            // Full screen capture - existing flow
            setBusy(true)
            overlay?.dismiss()
            main.postDelayed(timeoutRunnable, RESTORE_TIMEOUT_MS)

            if (AccessibilityScreenshot.isConnected()) {
                AccessibilityScreenshot.dismissNotificationShade()
                main.postDelayed({ captureWithAccessibility() }, 600)
                Log.i(TAG, "bubble: notification accessibility capture")
                return
            }

            // API < 30: fall back to MediaProjection CaptureActivity.
            try {
                startActivity(
                    Intent(this, CaptureActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                        .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
                Log.i(TAG, "bubble: notification capture activity started")
            } catch (t: Throwable) {
                Log.i(TAG, "bubble: cannot start capture activity: $t")
                setBusy(false)
            }
            return
        }

        // Region capture
        awaitingSelector = true
        overlay?.dismiss()
        AccessibilityScreenshot.dismissNotificationShade()
        main.postDelayed({
            if (!awaitingSelector) return@postDelayed
            awaitingSelector = false
            regionSelector?.show(
                onSelected = { rect -> startCaptureForRegion(rect) },
                onCancel = {}
            )
        }, 450)
    }

    /** Applies live size/alpha changes to the currently shown bubble. */
    private fun updateBubbleAppearance() {
        val bubbleView = bubble ?: return
        val currentParams = params ?: return

        val density = resources.displayMetrics.density
        val sizeDp = AppSettings.bubbleSizeDp(this)
        val newSize = (sizeDp * density).toInt()
        val alpha = AppSettings.bubbleAlpha(this)

        // Update container alpha
        bubbleView.alpha = alpha

        // Update progress bar size (~55% of bubble)
        val progressSize = (newSize * 0.55f).toInt()
        bubbleProgress?.layoutParams?.apply {
            width = progressSize
            height = progressSize
        }
        bubbleProgress?.requestLayout()

        // Update window layout params width/height
        currentParams.width = newSize
        currentParams.height = newSize

        // Clamp position to new size
        val (screenW, screenH) = screenSize()
        currentParams.x = currentParams.x.coerceIn(0, (screenW - newSize).coerceAtLeast(0))
        currentParams.y = currentParams.y.coerceIn(0, (screenH - newSize).coerceAtLeast(0))

        try {
            windowManager.updateViewLayout(bubbleView, currentParams)
            Log.i(TAG, "bubble: live resize size=$newSize alpha=$alpha pos=${currentParams.x},${currentParams.y}")
        } catch (t: Throwable) {
            Log.i(TAG, "bubble: live resize failed: $t")
        }
    }

    // --------------------------------------------------------- drag-to-close target

    private fun showDismissTarget() {
        if (dismissTarget != null) return
        if (!Settings.canDrawOverlays(this)) return

        val density = resources.displayMetrics.density
        val wrapperSize = (88 * density).toInt()
        val circleSize = (56 * density).toInt()
        val iconPadding = (14 * density).toInt()

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xCC1F2937.toInt())
            setStroke((1.5f * density).toInt().coerceAtLeast(1), 0x80FFFFFF.toInt())
        }

        val circle = android.widget.FrameLayout(this).apply {
            background = bg
            elevation = 6f * density
        }
        val closeIcon = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.WHITE)
            setPadding(iconPadding, iconPadding, iconPadding, iconPadding)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        circle.addView(
            closeIcon,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val wrapper = android.widget.FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(Color.TRANSPARENT)
        }
        wrapper.addView(
            circle,
            android.widget.FrameLayout.LayoutParams(circleSize, circleSize, Gravity.CENTER)
        )

        val layout = WindowManager.LayoutParams(
            wrapperSize,
            wrapperSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (48 * density).toInt()
        }

        try {
            windowManager.addView(wrapper, layout)
            dismissTarget = wrapper
            dismissCircle = circle
            dismissCircleBg = bg
            dismissArmed = false
            circle.alpha = 0f
            circle.scaleX = 0.7f
            circle.scaleY = 0.7f
            circle.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(140)
                .start()
        } catch (t: Throwable) {
            Log.i(TAG, "bubble: cannot show dismiss target: $t")
        }
    }

    private fun hideDismissTarget() {
        val target = dismissTarget ?: return
        dismissTarget = null
        dismissCircle = null
        dismissCircleBg = null
        dismissArmed = false
        try {
            windowManager.removeViewImmediate(target)
        } catch (_: Throwable) {
        }
    }

    private fun isOverDismissTarget(rawX: Float, rawY: Float): Boolean {
        val circle = dismissCircle ?: return false
        val density = resources.displayMetrics.density
        val cx: Float
        val cy: Float
        if (circle.width > 0 && circle.height > 0) {
            val loc = IntArray(2)
            circle.getLocationOnScreen(loc)
            cx = loc[0] + circle.width / 2f
            cy = loc[1] + circle.height / 2f
        } else {
            val (screenW, screenH) = screenSize()
            cx = screenW / 2f
            cy = screenH - 92f * density
        }
        val hitRadius = 76f * density
        val dx = rawX - cx
        val dy = rawY - cy
        return (dx * dx + dy * dy) <= hitRadius * hitRadius
    }

    private fun updateDismissTargetState(armed: Boolean, feedbackView: View) {
        if (dismissArmed == armed) return
        dismissArmed = armed
        dismissCircleBg?.setColor(if (armed) 0xE6DC2626.toInt() else 0xCC1F2937.toInt())
        val scale = if (armed) 1.22f else 1f
        dismissCircle?.animate()
            ?.scaleX(scale)
            ?.scaleY(scale)
            ?.setDuration(120)
            ?.start()
        if (armed) {
            feedbackView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
    }

    // ------------------------------------------------------------- drag / tap

    private inner class DragOrTap(
        private val view: View
    ) : View.OnTouchListener {

        private var startX = 0
        private var startY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var moved = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val layout = params ?: return false
            if (event.actionMasked == MotionEvent.ACTION_DOWN ||
                event.actionMasked == MotionEvent.ACTION_UP
            ) {
                Log.i(TAG, "bubble: touch ${event.actionMasked} at ${event.rawX},${event.rawY}")
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = layout.x
                    startY = layout.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (!moved && (abs(dx) > 12 || abs(dy) > 12)) {
                        moved = true
                        showDismissTarget()
                    }
                    if (moved) {
                        layout.x = startX + dx
                        layout.y = startY + dy
                        // Use current params.width (live size) for clamping
                        clamp(layout, layout.width)
                        try {
                            windowManager.updateViewLayout(view, layout)
                        } catch (_: Throwable) {
                        }
                        updateDismissTargetState(
                            isOverDismissTarget(event.rawX, event.rawY),
                            v
                        )
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val shouldClose = moved && isOverDismissTarget(event.rawX, event.rawY)
                    hideDismissTarget()
                    if (shouldClose) {
                        Log.i(TAG, "bubble: dismissed via drag to close")
                        stopSelf()
                    } else if (!moved) {
                        onTapped()
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    hideDismissTarget()
                    return true
                }
            }
            return true
        }
    }

    private fun clamp(layout: WindowManager.LayoutParams, size: Int) {
        val (screenW, screenH) = screenSize()
        layout.x = layout.x.coerceIn(0, (screenW - size).coerceAtLeast(0))
        layout.y = layout.y.coerceIn(0, (screenH - size).coerceAtLeast(0))
    }
}