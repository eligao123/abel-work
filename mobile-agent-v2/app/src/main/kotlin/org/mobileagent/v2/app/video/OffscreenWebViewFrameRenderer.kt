package org.mobileagent.v2.app.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.mobileagent.v2.app.EmergencyStopBus
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Decoupled frame provider so the canvas renderer does not depend on WebView directly.
 * Returning null always means "fall back to the native layout", never "abort the video".
 */
interface HtmlFrameProvider : AutoCloseable {
    fun renderSlideFrame(
        slideIndex: Int,
        rawHtml: String,
        localTimeSec: Double,
        slideProgress: Float,
    ): Bitmap?

    /**
     * Extended overload carrying audio RMS in [0f..1f] and optional local image assets
     * (`data:image/...` data URIs, total size capped at 512 KB). Default implementation simply
     * delegates to the 4-argument signature so existing providers stay source compatible.
     */
    fun renderSlideFrame(
        slideIndex: Int,
        rawHtml: String,
        localTimeSec: Double,
        slideProgress: Float,
        audioRms: Float,
        assetDataUris: Map<String, String>,
    ): Bitmap? = renderSlideFrame(slideIndex, rawHtml, localTimeSec, slideProgress)
}

/**
 * Single-instance offscreen WebView frame renderer for HTML_CANVAS scenes.
 *
 * Fail-closed sandbox:
 * - No network loads (blockNetworkLoads/blockNetworkImage + every intercepted request returns 403)
 * - No file/content access, no DOM/database storage, no bridge interface
 * - Sanitized HTML is loaded once per slide with loadDataWithBaseURL(null, ...)
 * - All WebView calls are marshalled onto the main Looper; render thread blocks on latches with
 *   bounded timeouts (3000ms page load, 500ms evaluate/draw) and degrades to null on any failure.
 */
@SuppressLint("SetJavaScriptEnabled")
class OffscreenWebViewFrameRenderer(
    context: Context,
    private val widthPx: Int,
    private val heightPx: Int,
    private val emergencyStopBus: EmergencyStopBus,
) : HtmlFrameProvider {

    private val appContext: Context = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val disabled = AtomicBoolean(false)
    private val allowNextMainDocLoad = AtomicBoolean(false)
    private val failedSlides: MutableSet<Int> =
        Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())

    private val renderedFrames = AtomicInteger(0)
    private val fallbackFrames = AtomicInteger(0)
    private val pageLoads = AtomicInteger(0)
    private val totalRenderNanos = AtomicLong(0L)
    private val totalDrawNanos = AtomicLong(0L)

    private val sanitizeLock = Any()
    private val sanitizedCache = HashMap<Int, HtmlSanitizeResult>()

    // Main-thread-confined state.
    private var webView: WebView? = null
    private var frameBitmap: Bitmap? = null
    private var frameCanvas: Canvas? = null
    private var loadedSlideIndex: Int = -1
    private var loadedHtml: String? = null
    private var currentLoad: PendingPageLoad? = null
    @Volatile
    private var slideNeedsWarmupDraw: Boolean = false

    private class PendingPageLoad(
        val slideIndex: Int,
        val html: String,
        val latch: CountDownLatch = CountDownLatch(1),
        val ok: AtomicBoolean = AtomicBoolean(false),
        val started: AtomicBoolean = AtomicBoolean(false),
    )

    override fun renderSlideFrame(
        slideIndex: Int,
        rawHtml: String,
        localTimeSec: Double,
        slideProgress: Float,
    ): Bitmap? = renderSlideFrame(slideIndex, rawHtml, localTimeSec, slideProgress, 0f, emptyMap())

    override fun renderSlideFrame(
        slideIndex: Int,
        rawHtml: String,
        localTimeSec: Double,
        slideProgress: Float,
        audioRms: Float,
        assetDataUris: Map<String, String>,
    ): Bitmap? {
        if (closed.get() || disabled.get() || emergencyStopBus.isKilled()) {
            fallbackFrames.incrementAndGet()
            return null
        }
        val startedNs = System.nanoTime()
        return try {
            val sanitizeResult = synchronized(sanitizeLock) {
                sanitizedCache.getOrPut(slideIndex) { HtmlSceneSanitizer.sanitize(rawHtml) }
            }
            val sanitizedHtml = when (sanitizeResult) {
                is HtmlSanitizeResult.Safe -> sanitizeResult.html
                is HtmlSanitizeResult.Rejected -> {
                    Log.w(TAG, "sanitize_rejected slide=$slideIndex reason=${sanitizeResult.reason}")
                    failedSlides.add(slideIndex)
                    fallbackFrames.incrementAndGet()
                    return null
                }
            }
            if (failedSlides.contains(slideIndex)) {
                fallbackFrames.incrementAndGet()
                return null
            }
            if (!loadSlideIfNeeded(slideIndex, sanitizedHtml)) {
                fallbackFrames.incrementAndGet()
                return null
            }
            if (emergencyStopBus.isKilled() || closed.get() || disabled.get()) {
                fallbackFrames.incrementAndGet()
                return null
            }
            val tSec = if (localTimeSec.isFinite()) localTimeSec.coerceAtLeast(0.0) else 0.0
            val progress = if (slideProgress.isFinite()) slideProgress.coerceIn(0f, 1f) else 0f
            val rms = if (audioRms.isFinite()) audioRms.coerceIn(0f, 1f) else 0f
            val assetsJson = buildAssetsJson(sanitizeAssetDataUris(assetDataUris))
            val drawStartedNs = System.nanoTime()
            val frame = evaluateAndDraw(slideIndex, tSec, progress, rms, assetsJson)
            if (frame != null && !frame.isRecycled) {
                totalDrawNanos.addAndGet(System.nanoTime() - drawStartedNs)
                renderedFrames.incrementAndGet()
                totalRenderNanos.addAndGet(System.nanoTime() - startedNs)
                frame
            } else {
                fallbackFrames.incrementAndGet()
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "render_error slide=$slideIndex: ${t.javaClass.simpleName}: ${t.message}")
            fallbackFrames.incrementAndGet()
            null
        }
    }

    /** Only `data:image/...` URIs are accepted; the accumulated UTF-8 size is capped at 512 KB. */
    private fun sanitizeAssetDataUris(assetDataUris: Map<String, String>): Map<String, String> {
        if (assetDataUris.isEmpty()) return emptyMap()
        val accepted = LinkedHashMap<String, String>()
        var totalBytes = 0
        for ((rawKey, rawValue) in assetDataUris) {
            val key = rawKey.trim()
            if (key.isEmpty() || key.length > 64) continue
            if (!rawValue.startsWith("data:image/", ignoreCase = true)) continue
            val bytes = rawValue.toByteArray(Charsets.UTF_8).size
            if (bytes <= 0 || totalBytes + bytes > MAX_ASSET_DATA_URI_BYTES) continue
            totalBytes += bytes
            accepted[key] = rawValue
        }
        return accepted
    }

    private fun buildAssetsJson(assets: Map<String, String>): String {
        if (assets.isEmpty()) return "{}"
        val sb = StringBuilder()
        sb.append('{')
        var first = true
        for ((key, value) in assets) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(jsonEscape(key)).append("\":\"").append(jsonEscape(value)).append('"')
        }
        sb.append('}')
        return sb.toString()
    }

    /** JSON-safe escaping including angle brackets, ampersand and line separators so nothing can break out of the inline script. */
    private fun jsonEscape(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '<' -> sb.append("\\u003c")
                '>' -> sb.append("\\u003e")
                '&' -> sb.append("\\u0026")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u").append(String.format(Locale.US, "%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }

    private fun loadSlideIfNeeded(slideIndex: Int, sanitizedHtml: String): Boolean {
        if (failedSlides.contains(slideIndex)) return false
        val load = PendingPageLoad(slideIndex, sanitizedHtml)
        val mainReady = CountDownLatch(1)
        mainHandler.post {
            try {
                if (closed.get() || emergencyStopBus.isKilled()) {
                    mainReady.countDown()
                    return@post
                }
                if (loadedSlideIndex == slideIndex && loadedHtml == sanitizedHtml && webView != null) {
                    load.started.set(true)
                    load.ok.set(true)
                    load.latch.countDown()
                    mainReady.countDown()
                    return@post
                }
                val view = ensureWebViewOnMain()
                if (view == null) {
                    mainReady.countDown()
                    return@post
                }
                loadedSlideIndex = -1
                loadedHtml = null
                currentLoad = load
                load.started.set(true)
                pageLoads.incrementAndGet()
                slideNeedsWarmupDraw = true
                allowNextMainDocLoad.set(true)
                view.loadDataWithBaseURL(null, sanitizedHtml, "text/html", "UTF-8", null)
                mainReady.countDown()
            } catch (t: Throwable) {
                Log.w(TAG, "load_error slide=$slideIndex: ${t.javaClass.simpleName}")
                mainReady.countDown()
            }
        }
        val mainCompleted = try {
            mainReady.await(MAIN_HOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!mainCompleted || !load.started.get()) {
            failedSlides.add(slideIndex)
            return false
        }
        val finished = try {
            load.latch.await(LOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            Log.w(TAG, "page_load_timeout slide=$slideIndex timeout_ms=$LOAD_TIMEOUT_MS")
            failedSlides.add(slideIndex)
            return false
        }
        if (!load.ok.get()) {
            Log.w(TAG, "page_load_blocked slide=$slideIndex")
            failedSlides.add(slideIndex)
            return false
        }
        return !emergencyStopBus.isKilled() && !closed.get()
    }

    @Suppress("DEPRECATION")
    private fun ensureWebViewOnMain(): WebView? {
        webView?.let { return it }
        if (closed.get() || disabled.get() || emergencyStopBus.isKilled()) return null
        return try {
            WebView.enableSlowWholeDocumentDraw()
            val view = WebView(appContext)
            view.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            view.setBackgroundColor(WARM_OBSIDIAN)
            view.isVerticalScrollBarEnabled = false
            view.isHorizontalScrollBarEnabled = false
            view.overScrollMode = View.OVER_SCROLL_NEVER
            view.settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                databaseEnabled = false
                blockNetworkLoads = true
                blockNetworkImage = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                loadsImagesAutomatically = true
                javaScriptCanOpenWindowsAutomatically = false
                mediaPlaybackRequiresUserGesture = true
                builtInZoomControls = false
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                setSupportMultipleWindows(false)
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val uri = request?.url
                    // Fail-open ONLY for our own sanitized inline document (main-frame data URL):
                    // WebView 113 routes loadDataWithBaseURL(null, ...) through this callback too.
                    // Every network/file/content subresource still gets a hard 403 empty response.
                    if (request?.isForMainFrame == true &&
                        uri?.scheme?.equals("data", ignoreCase = true) == true &&
                        allowNextMainDocLoad.compareAndSet(true, false)
                    ) {
                        return null
                    }
                    Log.w(TAG, "intercept_blocked scheme=${uri?.scheme} host=${uri?.host} len=${uri?.toString()?.length}")
                    return blockedResponse()
                }

                @Suppress("DEPRECATION")
                override fun shouldInterceptRequest(
                    view: WebView?,
                    url: String?,
                ): WebResourceResponse? {
                    Log.w(TAG, "intercept_legacy_blocked prefix=${url?.take(32)}")
                    return blockedResponse()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    Log.w(
                        TAG,
                        "page_error code=${error?.errorCode} desc=${error?.description} " +
                            "url=${request?.url?.scheme}:${request?.url?.host} main=${request?.isForMainFrame}",
                    )
                }

                @Suppress("DEPRECATION")
                override fun onReceivedError(
                    view: WebView?,
                    errorCode: Int,
                    description: String?,
                    failingUrl: String?,
                ) {
                    Log.w(TAG, "page_error_legacy code=$errorCode desc=$description prefix=${failingUrl?.take(40)}")
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean = true

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    allowNextMainDocLoad.set(false)
                    val load = currentLoad ?: return
                    if (!load.started.get()) return
                    if (!closed.get() && !emergencyStopBus.isKilled()) {
                        loadedSlideIndex = load.slideIndex
                        loadedHtml = load.html
                        load.ok.set(true)
                    }
                    currentLoad = null
                    load.latch.countDown()
                }
            }
            view.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    Log.w(
                        TAG,
                        "console level=${consoleMessage?.messageLevel()} msg=${consoleMessage?.message()} " +
                            "src=${consoleMessage?.sourceId()}:${consoleMessage?.lineNumber()}",
                    )
                    return true
                }
            }
            view.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, widthPx, heightPx)
            webView = view
            view
        } catch (t: Throwable) {
            Log.w(TAG, "webview_init_failed: ${t.javaClass.simpleName}: ${t.message}")
            disabled.set(true)
            null
        }
    }

    private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "UTF-8",
        403,
        "Forbidden",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0)),
    )

    private fun evaluateAndDraw(
        slideIndex: Int,
        tSec: Double,
        progress: Float,
        audioRms: Float = 0f,
        assetsJson: String = "{}",
    ): Bitmap? {
        val tArg = String.format(Locale.US, "%.4f", tSec)
        val progressArg = String.format(Locale.US, "%.4f", progress)
        val rmsArg = String.format(Locale.US, "%.4f", audioRms.coerceIn(0f, 1f))
        val script =
            "try{window.__assets=$assetsJson;" +
                "if(typeof window.__renderAt==='function'){window.__renderAt($tArg,$progressArg,$widthPx,$heightPx,$rmsArg);'OK';}else{'NO_FN';}}catch(e){'ERR:'+e;}"
        for (attempt in 0 until EVAL_ATTEMPTS) {
            val latch = CountDownLatch(1)
            val result = AtomicReference<Bitmap?>(null)
            val rawResult = AtomicReference<String?>(null)
            mainHandler.post {
                try {
                    if (closed.get() || emergencyStopBus.isKilled()) {
                        latch.countDown()
                        return@post
                    }
                    val view = webView ?: ensureWebViewOnMain()
                    if (view == null) {
                        latch.countDown()
                        return@post
                    }
                    val callback = ValueCallback<String> { raw ->
                        var deferred = false
                        try {
                            val value = raw ?: ""
                            rawResult.set(value)
                            if (!closed.get() && !emergencyStopBus.isKilled() && value.contains("OK")) {
                                val bitmap = ensureFrameBitmapOnMain()
                                val canvas = frameCanvas
                                if (bitmap != null && canvas != null) {
                                    canvas.drawColor(WARM_OBSIDIAN)
                                    view.invalidate()
                                    view.draw(canvas)
                                    if (slideNeedsWarmupDraw && isUniformFrame(bitmap)) {
                                        var attempts = 0
                                        fun retryWarmupDraw() {
                                            try {
                                                if (closed.get() || emergencyStopBus.isKilled()) {
                                                    slideNeedsWarmupDraw = false
                                                    latch.countDown()
                                                    return
                                                }
                                                canvas.drawColor(WARM_OBSIDIAN)
                                                view.invalidate()
                                                view.draw(canvas)
                                                attempts += 1
                                                if (!isUniformFrame(bitmap) || attempts >= WARMUP_DRAW_RETRIES) {
                                                    slideNeedsWarmupDraw = false
                                                    result.set(bitmap)
                                                    latch.countDown()
                                                } else {
                                                    mainHandler.postDelayed({ retryWarmupDraw() }, WARMUP_DRAW_DELAY_MS)
                                                }
                                            } catch (t: Throwable) {
                                                Log.w(TAG, "warmup_draw_error slide=$slideIndex: ${t.javaClass.simpleName}")
                                                slideNeedsWarmupDraw = false
                                                latch.countDown()
                                            }
                                        }
                                        deferred = true
                                        mainHandler.postDelayed({ retryWarmupDraw() }, WARMUP_DRAW_DELAY_MS)
                                        return@ValueCallback
                                    }
                                    slideNeedsWarmupDraw = false
                                    result.set(bitmap)
                                }
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "draw_error slide=$slideIndex: ${t.javaClass.simpleName}")
                        } finally {
                            if (!deferred) latch.countDown()
                        }
                    }
                    view.evaluateJavascript(script, callback)
                } catch (t: Throwable) {
                    Log.w(TAG, "eval_error slide=$slideIndex: ${t.javaClass.simpleName}")
                    latch.countDown()
                }
            }
            val done = try {
                latch.await(EVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!done) {
                Log.w(TAG, "eval_timeout slide=$slideIndex timeout_ms=$EVAL_TIMEOUT_MS")
                failedSlides.add(slideIndex)
                return null
            }
            result.get()?.let { return it }
            val raw = rawResult.get()
            if (raw != null && raw.contains("NO_FN") && attempt < EVAL_ATTEMPTS - 1) {
                // onPageFinished can fire a beat before the inline driver function is visible.
                try {
                    Thread.sleep(EVAL_RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                continue
            }
            Log.w(TAG, "js_eval_failed slide=$slideIndex value=${raw?.take(80)}")
            logPageDiagnosticsOnMain(slideIndex)
            failedSlides.add(slideIndex)
            return null
        }
        return null
    }

    private fun logPageDiagnosticsOnMain(slideIndex: Int) {
        val diagLatch = CountDownLatch(1)
        mainHandler.post {
            try {
                val view = webView
                if (view == null) {
                    Log.w(TAG, "diag slide=$slideIndex webview=null")
                } else {
                    val diagScript =
                        "(function(){try{" +
                            "var c=document.getElementById('stage');" +
                            "var ctxOk='nocanvas';" +
                            "if(c){try{ctxOk=c.getContext('2d')?'ok':'nullctx';}catch(e){ctxOk='err:'+e;}}" +
                            "return ['ready='+document.readyState,'js='+(1+1),'scripts='+document.scripts.length," +
                            "'fn='+(typeof window.__renderAt),'href='+String(location.href||'').slice(0,40)," +
                            "'bodyLen='+(document.body?document.body.innerHTML.length:-1)," +
                            "'sc0Len='+(document.scripts[0]?document.scripts[0].text.length:-1)," +
                            "'ctx='+ctxOk].join('|');" +
                            "}catch(e){return 'DIAGERR:'+e;}})()"
                    val jsEnabled = view.settings.javaScriptEnabled
                    view.evaluateJavascript(diagScript, ValueCallback { value ->
                        Log.w(TAG, "diag slide=$slideIndex jsEnabled=$jsEnabled $value")
                        diagLatch.countDown()
                    })
                }
            } catch (t: Throwable) {
                Log.w(TAG, "diag_error slide=$slideIndex: ${t.javaClass.simpleName}")
                diagLatch.countDown()
            }
            if (webView == null) diagLatch.countDown()
        }
        try {
            diagLatch.await(EVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun isUniformFrame(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0 || bitmap.isRecycled) return true
        val fx = floatArrayOf(0.2f, 0.5f, 0.8f)
        val fy = floatArrayOf(0.25f, 0.5f, 0.75f)
        val first = bitmap.getPixel((w * fx[0]).toInt().coerceIn(0, w - 1), (h * fy[0]).toInt().coerceIn(0, h - 1))
        for (y in fy) {
            for (x in fx) {
                val px = bitmap.getPixel((w * x).toInt().coerceIn(0, w - 1), (h * y).toInt().coerceIn(0, h - 1))
                if (px != first) return false
            }
        }
        return true
    }

    private fun ensureFrameBitmapOnMain(): Bitmap? {
        val existing = frameBitmap
        if (existing != null && !existing.isRecycled) return existing
        return try {
            val created = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
            frameBitmap = created
            frameCanvas = Canvas(created)
            created
        } catch (t: Throwable) {
            Log.w(TAG, "bitmap_create_failed: ${t.javaClass.simpleName}")
            disabled.set(true)
            null
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        allowNextMainDocLoad.set(false)
        val closeTask = Runnable {
            try {
                currentLoad?.let { load ->
                    currentLoad = null
                    load.latch.countDown()
                }
                val view = webView
                webView = null
                if (view != null) {
                    runCatching { view.stopLoading() }
                    runCatching { view.webChromeClient = null }
                    runCatching { view.webViewClient = WebViewClient() }
                    runCatching { view.removeAllViews() }
                    runCatching { view.destroy() }
                }
                val bitmap = frameBitmap
                frameBitmap = null
                frameCanvas = null
                if (bitmap != null && !bitmap.isRecycled) {
                    bitmap.recycle()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "close_error: ${t.javaClass.simpleName}")
            }
            logSummary()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            closeTask.run()
        } else {
            val done = CountDownLatch(1)
            mainHandler.post {
                try {
                    closeTask.run()
                } finally {
                    done.countDown()
                }
            }
            try {
                done.await(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun logSummary() {
        val okFrames = renderedFrames.get()
        val fallback = fallbackFrames.get()
        val avgFrameMs = if (okFrames > 0) totalRenderNanos.get() / 1_000_000.0 / okFrames else 0.0
        val avgDrawMs = if (okFrames > 0) totalDrawNanos.get() / 1_000_000.0 / okFrames else 0.0
        Log.i(
            TAG,
            "HTML_CANVAS summary frames_ok=$okFrames frames_fallback=$fallback " +
                "avg_frame_ms=${String.format(Locale.US, "%.2f", avgFrameMs)} " +
                "avg_draw_ms=${String.format(Locale.US, "%.2f", avgDrawMs)} " +
                "page_loads=${pageLoads.get()} loaded_slide=$loadedSlideIndex",
        )
    }

    companion object {
        private const val TAG = "OffscreenWebView"
        private const val LOAD_TIMEOUT_MS = 3_000L
        private const val EVAL_TIMEOUT_MS = 500L
        private const val EVAL_ATTEMPTS = 4
        private const val EVAL_RETRY_DELAY_MS = 80L
        private const val WARMUP_DRAW_RETRIES = 4
        private const val WARMUP_DRAW_DELAY_MS = 45L
        private const val MAIN_HOP_TIMEOUT_MS = 1_500L
        private const val CLOSE_TIMEOUT_MS = 2_000L
        private const val MAX_ASSET_DATA_URI_BYTES = 512 * 1024
        private const val WARM_OBSIDIAN = 0xFF0E0D0C.toInt()
    }
}