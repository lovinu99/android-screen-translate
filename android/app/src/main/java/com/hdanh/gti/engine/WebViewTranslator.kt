package com.hdanh.gti.engine

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import com.hdanh.gti.core.GtiException
import com.hdanh.gti.core.TranslatedImage
import com.hdanh.gti.core.parseResponse
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Productized WebView transport.
 *
 * The page computes its own `X-Goog-BatchExecute-Bgr` token; this class only:
 *  1. makes sure the Images tab and its image input exist,
 *  2. installs a fetch/XHR hook that keeps the raw batchexecute body,
 *  3. injects the image as a `File` (no file chooser, no user activation),
 *  4. streams the body back in chunks and hands it to the Rust core.
 *
 * No remote debugging is involved, so this works in a release build.
 */
class WebViewTranslator(private val web: WebView) {

    sealed class Outcome {
        data class Success(val image: TranslatedImage, val rawBodyChars: Int) : Outcome()
        data class Rejected(val error: GtiException) : Outcome()
        data class Transport(val message: String) : Outcome()
    }

    private companion object {
        const val IMAGES_HREF = "op=images"
        const val READY_TIMEOUT_MS = 60_000L
        const val TRANSLATE_TIMEOUT_MS = 90_000L
        const val POLL_MS = 100L
        const val CHUNK = 350_000
        const val MIN_BODY_CHARS = 1_000
        const val TAB_CLICK_DELAY_MS = 250L
        const val INPUT_WAIT_DELAY_MS = 150L
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    private var preparing = false
    private var ready = false
    private var prepGen = 0
    private var lastSource = "auto"
    private var lastTarget = "vi"

    // ---------------------------------------------------------------- warm-up

    /** Call from `WebViewClient.onPageFinished`. */
    fun onPageFinished(url: String?) {
        if (url == null || !url.contains("translate.google.com")) return
        // A new document means the hook and tab state are gone; rebuild them.
        ready = false
        preparing = false
        prepGen++
        prepare()
    }

    /** Load the Images tab for a language pair, replacing any current page. */
    fun open(sourceLanguage: String, targetLanguage: String) {
        lastSource = sourceLanguage
        lastTarget = targetLanguage
        ready = false
        preparing = false
        prepGen++
        web.loadUrl(imagesUrl(sourceLanguage, targetLanguage))
    }

    private fun imagesUrl(source: String, target: String) =
        "https://translate.google.com/?sl=$source&tl=$target&op=images"

    /**
     * The result view replaces the upload input, so a second translation on the same
     * page has nowhere to inject. If the input is gone, reload the page and wait for
     * the hook to be installed again.
     */
    private fun ensureInputOrReload(callback: (Boolean) -> Unit) {
        web.evaluateJavascript(HAS_IMAGE_INPUT_JS) { raw ->
            if (raw == "1") {
                callback(true)
            } else {
                ready = false
                preparing = false
                prepGen++
                web.loadUrl(imagesUrl(lastSource, lastTarget))
                awaitReady(System.currentTimeMillis() + READY_TIMEOUT_MS, callback)
            }
        }
    }

    /** Ensure the Images tab, image input and hook are present. */
    fun warmUp(callback: (Boolean) -> Unit) {
        if (ready) {
            callback(true)
            return
        }
        prepare()
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        awaitReady(deadline, callback)
    }

    private fun prepare() {
        if (preparing) return
        preparing = true
        val gen = prepGen
        selectImagesTab(attemptsLeft = 25, gen)
    }

    /** Pre-warm for the next translation after the current one finishes. */
    private fun resetForNext() {
        ready = false
        preparing = false
        prepGen++
        web.loadUrl(imagesUrl(lastSource, lastTarget))
    }

    private fun selectImagesTab(attemptsLeft: Int, gen: Int) {
        if (gen != prepGen) return
        if (ready || attemptsLeft <= 0) {
            preparing = false
            return
        }
        web.evaluateJavascript("location.href") { raw ->
            if (gen != prepGen) return@evaluateJavascript
            val href = decodeString(raw) ?: ""
            if (href.contains(IMAGES_HREF)) {
                waitForImageInput(attemptsLeft = 60, gen)
            } else {
                web.evaluateJavascript(CLICK_IMAGES_TAB_JS) {
                    if (gen == prepGen) {
                        main.postDelayed({ selectImagesTab(attemptsLeft - 1, gen) }, TAB_CLICK_DELAY_MS)
                    }
                }
            }
        }
    }

    private fun waitForImageInput(attemptsLeft: Int, gen: Int) {
        if (gen != prepGen) return
        if (ready) {
            preparing = false
            return
        }
        if (attemptsLeft <= 0) {
            preparing = false
            return
        }
        web.evaluateJavascript(HAS_IMAGE_INPUT_JS) { raw ->
            if (gen != prepGen) return@evaluateJavascript
            if (raw == "1") {
                web.evaluateJavascript(HOOK_JS) {
                    if (gen == prepGen) {
                        ready = true
                        preparing = false
                    }
                }
            } else {
                if (gen == prepGen) {
                    main.postDelayed({ waitForImageInput(attemptsLeft - 1, gen) }, INPUT_WAIT_DELAY_MS)
                }
            }
        }
    }

    private fun awaitReady(deadline: Long, callback: (Boolean) -> Unit) {
        if (ready) {
            callback(true)
            return
        }
        if (System.currentTimeMillis() > deadline) {
            callback(false)
            return
        }
        main.postDelayed({ awaitReady(deadline, callback) }, POLL_MS)
    }

    // ------------------------------------------------------------- translate

    fun translate(
        imageBytes: ByteArray,
        mime: String,
        callback: (Outcome) -> Unit
    ) {
        if (!busy.compareAndSet(false, true)) {
            callback(Outcome.Transport("a translation is already running"))
            return
        }

        warmUp { isReady ->
            if (!isReady) {
                finish(callback, Outcome.Transport("Translate page did not become ready"), resetPage = false)
            } else if (imageBytes.isEmpty()) {
                finish(callback, Outcome.Transport("input image is empty"), resetPage = false)
            } else {
                val resolvedMime = mime.ifEmpty {
                    com.hdanh.gti.core.detectMime(imageBytes) ?: ""
                }
                if (resolvedMime.isEmpty()) {
                    finish(callback, Outcome.Transport("unsupported image format"), resetPage = false)
                } else {
                    // After a result the page removes the upload input; reload and re-arm.
                    ensureInputOrReload { inputReady ->
                        if (!inputReady) {
                            finish(callback, Outcome.Transport("Translate page lost its upload input"), resetPage = false)
                        } else {
                            injectChunked(imageBytes, resolvedMime) { error ->
                                if (error != null) {
                                    finish(
                                        callback,
                                        Outcome.Transport("could not inject the image: $error")
                                    )
                                } else {
                                    awaitCapturedBody(
                                        deadline = System.currentTimeMillis() + TRANSLATE_TIMEOUT_MS
                                    ) { body ->
                                        if (body == null) {
                                            finish(
                                                callback,
                                                Outcome.Transport("no translation response from the page")
                                            )
                                        } else {
                                            parseOffThread(
                                                body, imageBytes
                                            ) { outcome ->
                                                finish(callback, outcome)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun finish(callback: (Outcome) -> Unit, outcome: Outcome, resetPage: Boolean = true) {
        busy.set(false)
        callback(outcome) // deliver result to UI FIRST with zero delay
        if (resetPage && !busy.get()) {
            resetForNext()
        }
    }

    // ---------------------------------------------------------------- inject

    /** Push base64 in slices so a multi-megabyte screenshot never crosses Binder at once. */
    private fun injectChunked(imageBytes: ByteArray, mime: String, done: (String?) -> Unit) {
        val base64 = android.util.Base64.encodeToString(imageBytes, android.util.Base64.NO_WRAP)
        web.evaluateJavascript("window.__gtiB64=''") {
            appendChunk(base64, 0, mime, done)
        }
    }

    private fun appendChunk(base64: String, offset: Int, mime: String, done: (String?) -> Unit) {
        if (offset >= base64.length) {
            commitInjection(mime, done)
            return
        }
        val end = minOf(offset + CHUNK, base64.length)
        val slice = base64.substring(offset, end)
        val script = "window.__gtiB64 += ${JSONObject.quote(slice)}; window.__gtiB64.length"
        web.evaluateJavascript(script) {
            appendChunk(base64, end, mime, done)
        }
    }

    private fun commitInjection(mime: String, done: (String?) -> Unit) {
        val ext = com.hdanh.gti.core.extensionForMime(mime)
        val script = """
            (function(){
              window.__gti = [];
              window.__gtiBody = '';
              var inputs = [].slice.call(document.querySelectorAll('input[type=file]'));
              var el = null;
              for (var i = 0; i < inputs.length; i++) {
                if ((inputs[i].accept || '').indexOf('image') >= 0) el = inputs[i];
              }
              if (!el) return 'NO_IMAGE_INPUT';
              var bin = atob(window.__gtiB64 || '');
              var arr = new Uint8Array(bin.length);
              for (var k = 0; k < bin.length; k++) arr[k] = bin.charCodeAt(k);
              var file = new File([arr], 'capture.${ext}', { type: ${JSONObject.quote(mime)} });
              var dt = new DataTransfer();
              dt.items.add(file);
              el.files = dt.files;
              if (el.files.length < 1) return 'ASSIGN_FAILED';
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              window.__gtiB64 = '';
              return 'INJECTED ' + arr.length;
            })()
        """.trimIndent()
        web.evaluateJavascript(script) { raw ->
            val result = decodeString(raw) ?: "null"
            done(if (result.startsWith("INJECTED")) null else result)
        }
    }

    // --------------------------------------------------------------- capture

    private fun awaitCapturedBody(deadline: Long, callback: (String?) -> Unit) {
        if (System.currentTimeMillis() > deadline) {
            callback(null)
            return
        }
        web.evaluateJavascript(SELECT_BODY_JS) { raw ->
            val length = raw?.trim()?.toIntOrNull() ?: 0
            if (length > MIN_BODY_CHARS) {
                pullChunks(length, callback)
            } else {
                main.postDelayed({ awaitCapturedBody(deadline, callback) }, POLL_MS)
            }
        }
    }

    private fun pullChunks(total: Int, callback: (String?) -> Unit) {
        val buffer = StringBuilder(total)
        fun step(offset: Int) {
            if (offset >= total) {
                callback(buffer.toString())
                return
            }
            val end = minOf(offset + CHUNK, total)
            val script = "window.__gtiBody.substr($offset, ${end - offset})"
            web.evaluateJavascript(script) { raw ->
                val part = decodeString(raw)
                if (part == null) {
                    callback(null)
                } else {
                    buffer.append(part)
                    step(end)
                }
            }
        }
        step(0)
    }

    // ----------------------------------------------------------------- parse

    private fun parseOffThread(
        body: String,
        imageBytes: ByteArray,
        callback: (Outcome) -> Unit
    ) {
        worker.execute {
            val outcome = try {
                Outcome.Success(parseResponse(body, imageBytes), body.length)
            } catch (e: GtiException) {
                Outcome.Rejected(e)
            } catch (t: Throwable) {
                Outcome.Transport("core call failed: $t")
            }
            main.post { callback(outcome) }
        }
    }

    fun shutdown() {
        prepGen++
        worker.shutdownNow()
        main.removeCallbacksAndMessages(null)
    }

    // ---------------------------------------------------------------- helpers

    private fun decodeString(raw: String?): String? {
        if (raw == null || raw == "null") return null
        return try {
            JSONTokener(raw).nextValue() as? String
        } catch (t: Throwable) {
            null
        }
    }

    private val CLICK_IMAGES_TAB_JS = """
        (function(){
          var els = [].slice.call(document.querySelectorAll('a,button,[role=tab]'));
          for (var i = 0; i < els.length; i++) {
            var t = (els[i].innerText || els[i].textContent || '').trim();
            if (t === 'Images' || t === 'Hình ảnh') { els[i].click(); return 'clicked ' + t; }
          }
          return 'no images tab';
        })()
    """.trimIndent()

    private val HAS_IMAGE_INPUT_JS = """
        (function(){
          var inputs = [].slice.call(document.querySelectorAll('input[type=file]'));
          for (var i = 0; i < inputs.length; i++) {
            if ((inputs[i].accept || '').indexOf('image') >= 0) return 1;
          }
          return 0;
        })()
    """.trimIndent()

    private val HOOK_JS = """
        (function(){
          if (window.__gtiHooked) return 'already';
          window.__gtiHooked = true;
          window.__gti = [];
          var of = window.fetch;
          if (of) {
            window.fetch = function(){
              var a = arguments;
              var url = (a[0] && a[0].url) ? a[0].url : String(a[0]);
              var p = of.apply(this, a);
              if (url.indexOf('batchexecute') >= 0) {
                p.then(function(r){
                  r.clone().text().then(function(t){
                    window.__gti.push({ src: 'fetch', u: url, t: t });
                  }).catch(function(){});
                }).catch(function(){});
              }
              return p;
            };
          }
          var oo = XMLHttpRequest.prototype.open;
          var os = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.open = function(m, u) {
            this.__gtiUrl = String(u);
            return oo.apply(this, arguments);
          };
          XMLHttpRequest.prototype.send = function() {
            var x = this;
            if (x.__gtiUrl && x.__gtiUrl.indexOf('batchexecute') >= 0) {
              x.addEventListener('load', function(){
                try { window.__gti.push({ src: 'xhr', u: x.__gtiUrl, t: x.responseText }); } catch (e) {}
              });
            }
            return os.apply(this, arguments);
          };
          return 'hooked';
        })()
    """.trimIndent()

    private val SELECT_BODY_JS = """
        (function(){
          var list = window.__gti || [];
          var best = '';
          for (var i = 0; i < list.length; i++) {
            var t = list[i] && list[i].t;
            if (t && t.length > best.length) best = t;
          }
          window.__gtiBody = best;
          return best.length;
        })()
    """.trimIndent()
}
