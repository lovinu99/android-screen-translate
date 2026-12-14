package com.hdanh.gti

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Toast
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import com.hdanh.gti.bubble.BubbleService
import com.hdanh.gti.capture.AccessibilityScreenshot
import com.hdanh.gti.capture.CaptureBus
import com.hdanh.gti.capture.CaptureService
import com.hdanh.gti.capture.ResultOverlay
import com.hdanh.gti.capture.SecureTestActivity
import com.hdanh.gti.core.GtiException
import com.hdanh.gti.core.TranslatedImage
import com.hdanh.gti.core.parseResponse
import com.hdanh.gti.engine.WebViewTranslator
import com.hdanh.gti.settings.AppSettings
import com.hdanh.gti.ui.AppScreens
import com.hdanh.gti.ui.BubbleState
import com.hdanh.gti.ui.theme.GtiTheme
import java.io.File

/**
 * WebView feasibility proof of concept with Compose + Material 3 UI.
 *
 * Goal: find out whether an Android WebView can drive Google Translate's image
 * translation (which needs a page-generated `X-Goog-BatchExecute-Bgr` token) and
 * whether the result can be pulled back out of the page.
 *
 * Three bottom-nav destinations: Translate (mode toggle, permissions, power button),
 * Bubble (size/opacity sliders, live preview), Logs (debug actions, log output).
 * The WebView engine stays attached via AndroidView across all tabs.
 */
class MainActivity : ComponentActivity() {

    companion object {
        const val TAG = "GTI"
        const val HOME = "https://translate.google.com/?sl=auto&tl=vi&op=images"
        private const val REQ_PROJECTION = 1001
        private const val REQ_OVERLAY = 1002
        private const val REQ_NOTIFICATIONS = 1003
        // New request code for notification permission when toggling notification mode
        private const val REQ_NOTIFY_MODE = 1004
    }

    private lateinit var web: WebView
    private lateinit var engine: WebViewTranslator
    private lateinit var overlay: ResultOverlay
    private val projectionManager by lazy { getSystemService(MediaProjectionManager::class.java) }
    private var pendingUri: Uri? = null
    private var pendingName: String = ""
    private var pendingAction: String? = null
    private var frameHandler: ((ByteArray, Int, Int) -> Unit)? = null
    private var errorHandler: ((String) -> Unit)? = null
    private val logBuf = StringBuilder()

    // Compose state
    private var logText by mutableStateOf("")
    private var refreshTick by mutableIntStateOf(0)
    private var pendingToggle = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WebView.setWebContentsDebuggingEnabled(true)

        // Create WebView once in onCreate - must stay attached even when not visible
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = chrome
            webViewClient = client
            addJavascriptInterface(Bridge(), "GTIBridge")
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }

        engine = WebViewTranslator(web)

        overlay = ResultOverlay(this)
        frameHandler = { bytes, width, height ->
            runOnUiThread { onCaptured(bytes, width, height) }
        }
        errorHandler = { message ->
            runOnUiThread {
                log("CAPTURE ERROR: $message")
                overlay.showMessage("Capture failed: $message")
            }
        }
        CaptureBus.onFrame = frameHandler
        CaptureBus.onError = errorHandler

        val src = AppSettings.sourceLanguage(this)
        val tgt = AppSettings.targetLanguage(this)
        engine.open(src, tgt)
        log("loaded $src -> $tgt images page")
        pendingAction = intent?.getStringExtra("action")

        // Set up Compose UI
        setContentView(ComposeView(this).apply {
            setContent {
                GtiTheme {
                    AppScreens(
                        activity = this@MainActivity,
                        webView = web,
                        runAction = ::runAction,
                        onToggleService = ::toggleBubble,
                        onModeSelected = ::onModeSelected,
                        onRequestNotificationPermission = ::requestNotificationPermissionFromCard,
                        onLanguageChanged = ::onLanguageChanged,
                        logText = logText,
                        refreshTick = refreshTick,
                    )
                }
            }
        })
    }

    private fun runAction(action: String) {
        log("ACTION $action")
        when (action) {
            "webp" -> supply("sample.webp")
            "jpg" -> supply("sample.jpg")
            "png" -> supply("sample.png")
            "dump" -> dump()
            "grab" -> grab()
            "reload" -> engine.open(AppSettings.sourceLanguage(this), AppSettings.targetLanguage(this))
            "rust" -> rustCheck()
            "engine" -> engineCheck()
            "engpng" -> engineAssetCheck("sample.png", "image/png")
            "big" -> bigCheck()
            "cap" -> startCapture()
            "a11y" -> a11yCapture()
            "burst", "a11yburst" -> a11yBurst()
            "a11ysettings" -> openAccessibilitySettings()
            "clear" -> {
                logBuf.setLength(0)
                logText = ""
            }
            "secure" -> startActivity(Intent(this, SecureTestActivity::class.java))
            "bubble" -> {
                BubbleService.start(this)
                log("bubble service started")
            }
            "unbubble" -> {
                BubbleService.stop(this)
                log("bubble service stopped")
            }
            "msg" -> {
                overlay.showMessage("No text found on this screen")
                log("test: failure overlay shown")
            }
            "tiny" -> {
                web.layoutParams = ViewGroup.LayoutParams(1, 1)
                web.requestLayout()
                log("web resized to 1x1 (attached)")
            }
            "hide" -> {
                web.visibility = android.view.View.GONE
                log("web visibility GONE (attached)")
            }
            "restore" -> {
                web.visibility = android.view.View.VISIBLE
                web.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                web.requestLayout()
                log("web restored to full size")
            }
            else -> log("unknown action $action")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("action")?.let { action ->
            log("NEW INTENT $action")
            web.postDelayed({ runAction(action) }, 1200)
        }
    }

    private val client = object : WebViewClient() {
        override fun onPageFinished(view: WebView?, url: String?) {
            log("page finished: $url")
            if (this@MainActivity::engine.isInitialized) {
                engine.onPageFinished(url)
            }
            val action = pendingAction
            if (action != null) {
                pendingAction = null
                web.postDelayed({ runAction(action) }, 2000)
            }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            log("net error ${error?.errorCode} ${request?.url}")
        }
    }

    private val chrome = object : WebChromeClient() {
        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            val uri = pendingUri
            if (uri == null) {
                log("file chooser opened with no pending file (manual mode)")
                return false
            }
            pendingUri = null
            log("supplying $pendingName to page file input")
            filePathCallback?.onReceiveValue(arrayOf(uri))
            return true
        }

        override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
            log("js: ${msg?.message()}")
            return true
        }
    }

    private fun assetFile(name: String): File {
        val target = File(cacheDir, name)
        if (!target.exists() || target.length() == 0L) {
            assets.open(name).use { input -> target.outputStream().use { input.copyTo(it) } }
        }
        return target
    }

    private fun supply(asset: String) {
        try {
            pendingName = asset
            val file = assetFile(asset)
            pendingUri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
            log("prepared $asset (${file.length()} bytes) -> $pendingUri")
            web.evaluateJavascript(
                "(function(){var i=document.querySelectorAll('input[type=file]');" +
                    "if(!i.length)return 'NO_FILE_INPUT';" +
                    "var el=i[i.length-1];el.click();return 'CLICKED';})()"
            ) { r -> log("click -> ${unquote(r)}") }
        } catch (t: Throwable) {
            log("supply failed: $t")
        }
    }

    // ---------------------------------------------------------------- capture

    /**
     * Turn the floating bubble/notification on or off. Turning it on also leaves the app in bubble mode,
     * so the bubble is immediately usable over whatever is next; the green state is what you see on return.
     */
    private fun toggleBubble() {
        banner("BUBBLE")
        if (BubbleState.active.value) {
            pendingToggle = false
            BubbleService.stop(this)
            log("bubble service stopped")
        } else {
            startBubbleOrNotification(leaveAppInBubbleMode = true)
        }
    }

    private fun onModeSelected(newMode: String) {
        AppSettings.setMode(this, newMode)
        log("mode set to $newMode")
        if (BubbleState.active.value) {
            startBubbleOrNotification(leaveAppInBubbleMode = false)
        }
    }

    private fun requestNotificationPermissionFromCard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFY_MODE
            )
        }
    }

    private fun onLanguageChanged(source: String, target: String) {
        AppSettings.setSourceLanguage(this, source)
        AppSettings.setTargetLanguage(this, target)
        engine.open(source, target)
        log("language set to $source -> $target")
    }

    private fun startBubbleOrNotification(
        skipNotificationCheck: Boolean = false,
        leaveAppInBubbleMode: Boolean = true,
    ) {
        val mode = AppSettings.mode(this)
        if (!Settings.canDrawOverlays(this)) {
            pendingToggle = true
            log("capture: overlay permission not granted, requesting")
            startActivityForResult(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                ),
                REQ_OVERLAY
            )
            return
        }
        if (!skipNotificationCheck &&
            mode == AppSettings.MODE_NOTIFICATION &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingToggle = true
            log("notification mode: requesting notification permission")
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFY_MODE
            )
            return
        }
        pendingToggle = false
        BubbleService.start(this)
        log("bubble service started (mode=$mode)")
        if (mode == AppSettings.MODE_BUBBLE && leaveAppInBubbleMode) {
            moveTaskToBack(true)
            log("leaving the app")
        }
    }

    private fun startCapture() {
        banner("CAPTURE")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            // Without this the foreground-service notification is silent. Capture still works
            // either way, so the result is not blocked on the grant.
            log("capture: requesting notification permission")
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFICATIONS
            )
            return
        }
        beginCapture()
    }

    // ------------------------------------------------- accessibility experiment

    private fun openAccessibilitySettings() {
        startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    /** One accessibility screenshot, then the existing translate + overlay path. */
    private fun a11yCapture() {
        banner("A11Y")
        if (!AccessibilityScreenshot.isSupported()) {
            log("a11y: needs Android 11+")
            return
        }
        if (!AccessibilityScreenshot.isEnabled(this)) {
            log("a11y: service not enabled, opening Settings")
            openAccessibilitySettings()
            return
        }
        AccessibilityScreenshot.request(
            maxDimension = AppSettings.maxImageDimension(this),
            jpegQuality = AppSettings.JPEG_QUALITY
        ) { result ->
            result.fold(
                onSuccess = { shot ->
                    log(
                        "a11y: captured ${shot.width}x${shot.height} ${shot.bytes.size}B " +
                            "in ${shot.latencyMs}ms mime=${shot.mimeType}"
                    )
                    onCaptured(shot.bytes, shot.width, shot.height, shot.mimeType)
                },
                onFailure = { error ->
                    val code = (error as? AccessibilityScreenshot.ScreenshotException)?.code
                    log("a11y: FAILED ${error::class.simpleName} code=$code msg=${error.message}")
                }
            )
        }
    }

    /** Five back-to-back requests, to observe the framework rate limit and memory behaviour. */
    private fun a11yBurst() {
        banner("A11Y BURST")
        repeat(5) { index ->
            val started = System.currentTimeMillis()
            AccessibilityScreenshot.request { result ->
                val elapsed = System.currentTimeMillis() - started
                result.fold(
                    onSuccess = { shot ->
                        log(
                            "a11y burst#$index OK ${shot.width}x${shot.height} " +
                                "${shot.bytes.size}B capture=${shot.latencyMs}ms total=${elapsed}ms"
                        )
                    },
                    onFailure = { error ->
                        val code = (error as? AccessibilityScreenshot.ScreenshotException)?.code
                        log(
                            "a11y burst#$index FAILED code=$code ${error.message} " +
                                "total=${elapsed}ms"
                        )
                    }
                )
            }
        }
    }

    private fun beginCapture() {
        // A previous result must not end up inside the next frame.
        overlay.dismiss()
        if (!Settings.canDrawOverlays(this)) {
            log("capture: overlay permission not granted, requesting")
            startActivityForResult(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                ),
                REQ_OVERLAY
            )
            return
        }
        log("capture: requesting MediaProjection consent")
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Ask for the whole display up front; otherwise the system dialog defaults to
            // "Share one app" and the user has to switch it every time.
            projectionManager.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            projectionManager.createScreenCaptureIntent()
        }
        startActivityForResult(captureIntent, REQ_PROJECTION)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_OVERLAY -> {
                if (Settings.canDrawOverlays(this)) {
                    log("capture: overlay permission granted")
                    if (pendingToggle) {
                        pendingToggle = false
                        startBubbleOrNotification()
                    } else {
                        startCapture()
                    }
                } else {
                    log("capture: overlay permission denied")
                    pendingToggle = false
                }
            }
            REQ_PROJECTION -> {
                if (resultCode == RESULT_OK && data != null) {
                    log("capture: consent granted, starting foreground service")
                    CaptureService.start(this, resultCode, data)
                } else {
                    log("capture: consent denied (resultCode=$resultCode)")
                }
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_NOTIFICATIONS -> {
                val granted = grantResults.firstOrNull() ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                log("capture: notification permission granted=$granted")
                beginCapture()
            }
            REQ_NOTIFY_MODE -> {
                val granted = grantResults.firstOrNull() ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                log("notification mode: notification permission granted=$granted")
                refreshTick++
                if (granted && pendingToggle) {
                    pendingToggle = false
                    startBubbleOrNotification(skipNotificationCheck = true)
                } else if (!granted) {
                    pendingToggle = false
                    Toast.makeText(this, "Allow notifications for Notification mode", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun onCaptured(bytes: ByteArray, width: Int, height: Int, mime: String = "image/png") {
        banner("CAPTURED")
        log("capture: ${bytes.size} bytes ${width}x$height, warming engine")
        engine.warmUp { ready ->
            if (!ready) {
                log("capture: engine not ready")
                overlay.showMessage("Translate page is not ready")
                return@warmUp
            }
            val started = System.currentTimeMillis()
            engine.translate(bytes, mime) { outcome ->
                val ms = System.currentTimeMillis() - started
                when (outcome) {
                    is WebViewTranslator.Outcome.Success -> {
                        val image = outcome.image
                        log(
                            "CAPTURE OK ${ms}ms in=${bytes.size} out=${image.imageBytes.size} " +
                                "mime=${image.mimeType} ocr=${image.originalText.length} " +
                                "tr=${image.translatedText.length} src=${image.sourceLanguage}"
                        )
                        log("CAPTURE OCR: " + image.originalText.take(100).replace("\n", " "))
                        log("CAPTURE TR:  " + image.translatedText.take(100).replace("\n", " "))
                        showResult(image)
                    }
                    is WebViewTranslator.Outcome.Rejected -> {
                        val error = outcome.error
                        log(
                            "CAPTURE REJECTED ${error::class.simpleName}: ${error.message}"
                        )
                        val message = when (error) {
                            is GtiException.ImageUnchanged -> "No text found on this screen"
                            is GtiException.Rpc -> "Translate server error ${error.code}"
                            is GtiException.Timeout -> "Translation timed out"
                            is GtiException.InvalidImage -> "Unsupported screenshot"
                            else -> "Could not translate this screen"
                        }
                        overlay.showMessage(message)
                    }
                    is WebViewTranslator.Outcome.Transport -> {
                        log("CAPTURE TRANSPORT: ${outcome.message}")
                        overlay.showMessage("Translation unavailable: ${outcome.message}")
                    }
                }
            }
        }
    }

    private fun showResult(image: TranslatedImage) {
        val bitmap = BitmapFactory.decodeByteArray(
            image.imageBytes,
            0,
            image.imageBytes.size
        )
        if (bitmap == null) {
            log("capture: result image could not be decoded")
            overlay.showMessage("Result image could not be decoded")
            return
        }
        if (!overlay.showImage(bitmap)) {
            bitmap.recycle()
            log("capture: overlay could not be shown (permission revoked?)")
            return
        }
        log("capture: overlay shown ${bitmap.width}x${bitmap.height}")
    }

    private fun engineAssetCheck(asset: String, mime: String) {
        banner("ENGINE $asset")
        val bytes = try {
            assets.open(asset).readBytes()
        } catch (t: Throwable) {
            log("engine: cannot read $asset: $t")
            return
        }
        engine.warmUp { ready ->
            if (!ready) {
                log("engine: not ready for $asset")
                return@warmUp
            }
            val started = System.currentTimeMillis()
            engine.translate(bytes, mime) { outcome ->
                val ms = System.currentTimeMillis() - started
                when (outcome) {
                    is WebViewTranslator.Outcome.Success -> log(
                        "ENGINE_ASSET OK ${ms}ms mime=${outcome.image.mimeType} " +
                            "bytes=${outcome.image.imageBytes.size} " +
                            "ocr=${outcome.image.originalText.length} " +
                            "tr=${outcome.image.translatedText.length} " +
                            "src=${outcome.image.sourceLanguage}"
                    )
                    is WebViewTranslator.Outcome.Rejected -> log(
                        "ENGINE_ASSET REJECTED ${outcome.error::class.simpleName}: ${outcome.error.message}"
                    )
                    is WebViewTranslator.Outcome.Transport -> log(
                        "ENGINE_ASSET TRANSPORT: ${outcome.message}"
                    )
                }
            }
        }
    }

    private fun bigCheck() {
        banner("BIG")
        val file = File(cacheDir, "screen.png")
        if (!file.exists()) {
            log("big: missing ${file.absolutePath}")
            return
        }
        val bytes = file.readBytes()
        log("big: input ${bytes.size} bytes")
        engine.warmUp { ready ->
            if (!ready) {
                log("big: engine not ready")
                return@warmUp
            }
            val t0 = System.currentTimeMillis()
            engine.translate(bytes, "image/png") { outcome ->
                val ms = System.currentTimeMillis() - t0
                when (outcome) {
                    is WebViewTranslator.Outcome.Success -> log(
                        "BIG OK ${ms}ms in=${bytes.size} out=${outcome.image.imageBytes.size} " +
                            "ocr=${outcome.image.originalText.length} " +
                            "tr=${outcome.image.translatedText.length} raw=${outcome.rawBodyChars}"
                    )
                    is WebViewTranslator.Outcome.Rejected -> log(
                        "BIG REJECTED ${outcome.error::class.simpleName}: ${outcome.error.message}"
                    )
                    is WebViewTranslator.Outcome.Transport -> log("BIG TRANSPORT: ${outcome.message}")
                }
            }
        }
    }

    private fun engineCheck() {
        banner("ENGINE")
        val bytes = try {
            assets.open("sample.webp").readBytes()
        } catch (t: Throwable) {
            log("engine: cannot read sample: $t")
            return
        }
        log("engine: warming up with ${bytes.size} bytes")
        engine.warmUp { ready ->
            log("engine: warmUp ready=$ready")
            if (!ready) return@warmUp
            val started = System.currentTimeMillis()
            engine.translate(bytes, "image/webp") { outcome ->
                val ms = System.currentTimeMillis() - started
                when (outcome) {
                    is WebViewTranslator.Outcome.Success -> log(
                        "ENGINE OK ${ms}ms bytes=${outcome.image.imageBytes.size} " +
                            "mime=${outcome.image.mimeType} ocr=${outcome.image.originalText.length} " +
                            "tr=${outcome.image.translatedText.length} src=${outcome.image.sourceLanguage} " +
                            "raw=${outcome.rawBodyChars}"
                    )
                    is WebViewTranslator.Outcome.Rejected -> log(
                        "ENGINE REJECTED ${outcome.error::class.simpleName}: ${outcome.error.message}"
                    )
                    is WebViewTranslator.Outcome.Transport -> log("ENGINE TRANSPORT: ${outcome.message}")
                }
            }
        }
    }

    private fun rustCheck() {
        banner("RUST CORE")
        try {
            val body = assets.open("fixture_webp.txt").bufferedReader().use { it.readText() }
            val input = assets.open("sample.webp").readBytes()
            log("rust: fixture ${body.length} chars, input ${input.size} bytes")
            val result = parseResponse(body, input)
            val head = result.imageBytes.take(8).joinToString(" ") {
                String.format("%02x", it)
            }
            log(
                "RUST OK bytes=${result.imageBytes.size} mime=${result.mimeType} " +
                    "ocr=${result.originalText.length} tr=${result.translatedText.length} " +
                    "src=${result.sourceLanguage} head=$head"
            )
            log("RUST OCR: ${result.originalText.take(80).replace("\n", " ")}")
            log("RUST TR:  ${result.translatedText.take(80).replace("\n", " ")}")
        } catch (e: GtiException) {
            log("RUST TYPED ERROR: ${e::class.simpleName} ${e.message}")
        } catch (t: Throwable) {
            log("RUST FAILED TO LOAD/CALL: $t")
        }
    }

    private fun dump() {
        banner("DUMP")
        web.evaluateJavascript(
            """
            (function(){
              var out=[];
              out.push('href='+location.href);
              out.push('title='+document.title);
              var imgs=[].slice.call(document.images).map(function(i){
                return (i.src||'').slice(0,70)+' | '+i.naturalWidth+'x'+i.naturalHeight;
              });
              out.push('images='+imgs.length);
              out.push(imgs.join(' ;; '));
              var b=document.body?document.body.innerText:'';
              out.push('textLen='+b.length);
              out.push('text='+b.replace(/\s+/g,' ').slice(0,900));
              return out.join('\n');
            })()
            """.trimIndent()
        ) { r -> log(unquote(r)) }
    }

    private fun grab() {
        banner("GRAB")
        web.evaluateJavascript(
            """
            (function(){
              var cands=[].slice.call(document.images).filter(function(i){
                return i.src&&(i.src.indexOf('blob:')===0||i.src.indexOf('data:')===0);
              });
              if(!cands.length){return 'NO_BLOB_IMAGE';}
              cands.sort(function(a,b){return b.naturalWidth*b.naturalHeight-a.naturalWidth*a.naturalHeight;});
              var img=cands[0];
              fetch(img.src).then(function(r){return r.blob();}).then(function(blob){
                var fr=new FileReader();
                fr.onload=function(){ GTIBridge.reportImage(fr.result, blob.type, img.naturalWidth, img.naturalHeight); };
                fr.onerror=function(){ GTIBridge.report('READ_FAIL'); };
                fr.readAsDataURL(blob);
              }).catch(function(e){ GTIBridge.report('FETCH_FAIL '+e); });
              return 'FETCHING '+img.src.slice(0,50)+' '+img.naturalWidth+'x'+img.naturalHeight;
            })()
            """.trimIndent()
        ) { r -> log(unquote(r)) }
    }

    inner class Bridge {
        @JavascriptInterface
        fun report(text: String) {
            runOnUiThread { log("bridge: $text") }
        }

        @JavascriptInterface
        fun reportImage(dataUrl: String, mime: String, w: Int, h: Int) {
            val comma = dataUrl.indexOf(',')
            if (comma < 0) {
                runOnUiThread { log("bridge: bad data url") }
                return
            }
            val bytes = android.util.Base64.decode(
                dataUrl.substring(comma + 1),
                android.util.Base64.DEFAULT
            )
            val ext = when {
                mime.contains("png") -> "png"
                mime.contains("jpeg") -> "jpg"
                mime.contains("webp") -> "webp"
                else -> "bin"
            }
            val out = File(cacheDir, "grab-${System.currentTimeMillis()}.$ext")
            out.writeBytes(bytes)
            runOnUiThread {
                log("GRABBED ${bytes.size} bytes ${w}x${h} mime=$mime -> ${out.absolutePath}")
            }
        }
    }

    private fun unquote(raw: String?): String {
        if (raw == null) return "null"
        var s = raw
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length - 1)
                .replace("\\n", "\n")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
        return s
    }

    private fun banner(what: String) {
        Log.i(TAG, "===== $what =====")
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        logBuf.append(message).append('\n')
        logText = logBuf.toString().takeLast(600)
    }

    override fun onDestroy() {
        // Only clear the bus if nobody (e.g. the bubble service) took it over since.
        if (CaptureBus.onFrame === frameHandler) CaptureBus.onFrame = null
        if (CaptureBus.onError === errorHandler) CaptureBus.onError = null
        overlay.dismiss()
        engine.shutdown()
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        log("cookies flushed")
    }

    override fun onResume() {
        super.onResume()
        BubbleService.reconcile(this)
        refreshTick++
    }
}