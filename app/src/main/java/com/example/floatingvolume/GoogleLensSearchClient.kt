package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.roundToInt

class GoogleLensSearchClient(
    private val context: Context,
    private val prefs: SharedPreferences
) {
    data class RelatedImageItem(
        val title: String,
        val sourceDomain: String,
        val thumbnailUrl: String,
        val targetUrl: String,
        val badge: String = ""
    )

    data class VisualSearchResult(
        val shortSummary: String,
        val fullInfo: String,
        val relatedImages: List<RelatedImageItem>,
        val sourceMode: String,
        val liveLensUrl: String,
        val needsVerification: Boolean = false
    )

    private val ioExecutor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val requestSeq = AtomicInteger(0)

    private val thumbCache = object : LruCache<String, Bitmap>(4096) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return max(1, value.byteCount / 1024)
        }
    }

    private var webView: WebView? = null
    private var hostContainer: FrameLayout? = null
    private var offscreenHost: FrameLayout? = null
    private var isOffscreenAttached: Boolean = false
    private var isLiveLensVisible: Boolean = false
    private var lastSearchFinalUrl: String = ""
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
    private var cachedUploadFileUri: Uri? = null
    private var cachedPromptForUpload: String = ""

    private var activeCallback: ((VisualSearchResult) -> Unit)? = null
    private var activeOcrFallback: String = ""
    private var activePrompt: String = ""
    private var activeRequestId: Int = 0
    private var scrapeTimeoutRunnable: Runnable? = null
    private var pollRunnables = mutableListOf<Runnable>()

    private fun dp(value: Float): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun runOnMainSyncOrPost(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    fun attachHostContainer(container: FrameLayout) {
        runOnMainSyncOrPost {
            hostContainer = container
            if (isLiveLensVisible) {
                mountWebViewIntoVisibleHost(lastSearchFinalUrl)
            }
        }
    }

    fun setLiveLensVisible(visible: Boolean, liveUrl: String = "") {
        runOnMainSyncOrPost {
            isLiveLensVisible = visible
            if (visible) {
                mountWebViewIntoVisibleHost(liveUrl)
            } else {
                val wv = webView
                if (wv != null && hostContainer != null && wv.parent === hostContainer) {
                    hostContainer?.removeView(wv)
                }
                if (activeCallback != null && activeRequestId != 0 && wv != null) {
                    mountWebViewIntoOffscreenHost(wv)
                } else {
                    releaseOffscreenHost()
                }
            }
        }
    }

    fun showLiveUrlInAttachedWebView(url: String) {
        setLiveLensVisible(visible = true, liveUrl = url)
    }

    fun cancelActiveSearch() {
        requestSeq.incrementAndGet()
        activeRequestId = 0
        cancelPendingCallbacks()
        runOnMainSyncOrPost {
            try { webView?.stopLoading() } catch (_: Exception) {}
            if (!isLiveLensVisible) {
                releaseOffscreenHost()
            }
        }
    }

    fun reparseCurrentPage(
        ocrFallbackText: String,
        prompt: String,
        onResult: (VisualSearchResult) -> Unit
    ) {
        val reqId = requestSeq.incrementAndGet()
        cancelPendingCallbacks()
        activeRequestId = reqId
        activeCallback = onResult
        activeOcrFallback = ocrFallbackText.trim()
        activePrompt = prompt.trim()

        runOnMainSyncOrPost {
            val wv = webView
            val currentUrl = wv?.url?.takeIf { it.startsWith("http") } ?: lastSearchFinalUrl
            if (wv == null || currentUrl.isBlank()) {
                deliverOfflineFallback(
                    reqId = reqId,
                    reason = "No active Live Lens page to re-parse",
                    ocrText = activeOcrFallback,
                    prompt = activePrompt,
                    liveUrl = currentUrl.ifBlank { "https://lens.google.com/" },
                    allowVerify = true
                )
                return@runOnMainSyncOrPost
            }
            try { CookieManager.getInstance().flush() } catch (_: Exception) {}
            if (!isLiveLensVisible) {
                mountWebViewIntoOffscreenHost(wv)
            }
            val r1 = Runnable {
                if (activeRequestId != reqId || activeCallback == null) return@Runnable
                extractDomSnapshotOnce(reqId, wv.url ?: currentUrl, finalAttempt = false)
            }
            val r2 = Runnable {
                if (activeRequestId != reqId || activeCallback == null) return@Runnable
                extractDomSnapshotOnce(reqId, wv.url ?: currentUrl, finalAttempt = true)
            }
            pollRunnables.add(r1)
            pollRunnables.add(r2)
            mainHandler.postDelayed(r1, 160L)
            mainHandler.postDelayed(r2, 1100L)
        }
    }

    fun isNetworkConnected(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    fun searchVisualCrop(
        cropBitmap: Bitmap,
        optionalPrompt: String,
        ocrFallbackText: String,
        onResult: (VisualSearchResult) -> Unit
    ) {
        val reqId = requestSeq.incrementAndGet()
        cancelPendingCallbacks()
        activeRequestId = reqId
        activeCallback = onResult
        activeOcrFallback = ocrFallbackText.trim()
        activePrompt = optionalPrompt.trim()
        lastSearchFinalUrl = ""

        if (!isNetworkConnected()) {
            deliverOfflineFallback(
                reqId = reqId,
                reason = "No internet connection",
                ocrText = activeOcrFallback,
                prompt = activePrompt
            )
            return
        }

        ioExecutor.execute {
            val jpegBytes = compressCropForLens(cropBitmap)
            if (jpegBytes == null || jpegBytes.isEmpty()) {
                mainHandler.post {
                    deliverOfflineFallback(reqId, "Unable to encode cropped image", activeOcrFallback, activePrompt)
                }
                return@execute
            }

            // Persist file URI for WebView file chooser fallback
            cachedUploadFileUri = saveJpegToCacheFileProvider(jpegBytes)
            cachedPromptForUpload = activePrompt

            val resolvedUrl = uploadCropToGoogleLensHttp(jpegBytes, cropBitmap.width, cropBitmap.height)
            mainHandler.post {
                if (activeRequestId != reqId) return@post
                val targetUrl = if (!resolvedUrl.isNullOrBlank()) {
                    appendPromptAndAiMode(resolvedUrl, activePrompt)
                } else {
                    "https://lens.google.com/upload"
                }
                startWebViewScrape(reqId, targetUrl, isUploadFallbackPage = resolvedUrl.isNullOrBlank())
            }
        }
    }

    fun askFollowUp(
        followUpPrompt: String,
        previousLiveUrl: String,
        ocrFallbackText: String,
        onResult: (VisualSearchResult) -> Unit
    ) {
        val cleanPrompt = followUpPrompt.trim()
        if (cleanPrompt.isBlank()) return
        val reqId = requestSeq.incrementAndGet()
        cancelPendingCallbacks()
        activeRequestId = reqId
        activeCallback = onResult
        activeOcrFallback = ocrFallbackText.trim()
        activePrompt = cleanPrompt

        if (!isNetworkConnected()) {
            deliverOfflineFallback(reqId, "Offline device", activeOcrFallback, cleanPrompt)
            return
        }

        val targetUrl = if (previousLiveUrl.contains("google.com/search")) {
            appendPromptAndAiMode(previousLiveUrl, cleanPrompt)
        } else {
            val contextHint = if (ocrFallbackText.isNotBlank()) {
                " " + ocrFallbackText.lineSequence().take(2).joinToString(" ").take(90)
            } else {
                ""
            }
            val encoded = URLEncoder.encode((cleanPrompt + contextHint).trim(), "UTF-8")
            "https://www.google.com/search?udm=50&q=$encoded"
        }

        mainHandler.post {
            if (activeRequestId != reqId) return@post
            startWebViewScrape(reqId, targetUrl, isUploadFallbackPage = false)
        }
    }

    fun loadThumbnail(url: String, onLoaded: (Bitmap?) -> Unit) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) {
            mainHandler.post { onLoaded(null) }
            return
        }
        thumbCache.get(cleanUrl)?.let { cached ->
            if (!cached.isRecycled) {
                mainHandler.post { onLoaded(cached) }
                return
            }
        }
        ioExecutor.execute {
            val bmp = try {
                if (cleanUrl.startsWith("data:image", ignoreCase = true) && cleanUrl.contains("base64,")) {
                    val b64 = cleanUrl.substringAfter("base64,")
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    decodeSampledBitmap(bytes, 240)
                } else if (cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
                    val conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 9000
                        readTimeout = 9000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", MOBILE_CHROME_UA)
                        val ck = try { CookieManager.getInstance().getCookie(cleanUrl) } catch (_: Exception) { null }
                        if (!ck.isNullOrBlank()) setRequestProperty("Cookie", ck)
                    }
                    if (conn.responseCode in 200..299) {
                        val bytes = conn.inputStream.use { it.readBytes() }
                        conn.disconnect()
                        decodeSampledBitmap(bytes, 240)
                    } else {
                        conn.disconnect()
                        null
                    }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
            if (bmp != null) {
                thumbCache.put(cleanUrl, bmp)
            }
            mainHandler.post { onLoaded(bmp) }
        }
    }

    fun openInExternalGoogleLensApp(bitmap: Bitmap) {
        try {
            val dir = File(context.cacheDir, "cutouts")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "lens_external_${System.currentTimeMillis()}.png")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val lensIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                setPackage("com.google.android.googlequicksearchbox")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolve = context.packageManager.resolveActivity(lensIntent, 0)
            if (resolve != null) {
                context.startActivity(lensIntent)
            } else {
                val chooser = Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    "Visual Search Image"
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(chooser)
            }
        } catch (_: Exception) {
            Toast.makeText(context, "Unable to open Google Lens app", Toast.LENGTH_SHORT).show()
        }
    }

    fun destroy() {
        requestSeq.incrementAndGet()
        activeRequestId = 0
        cancelPendingCallbacks()
        try {
            pendingFileCallback?.onReceiveValue(null)
        } catch (_: Exception) {}
        pendingFileCallback = null
        runOnMainSyncOrPost {
            releaseOffscreenHost()
            try {
                webView?.stopLoading()
                (webView?.parent as? ViewGroup)?.removeView(webView)
                webView?.destroy()
            } catch (_: Exception) {}
            webView = null
            hostContainer = null
            isLiveLensVisible = false
        }
    }

    private fun mountWebViewIntoVisibleHost(liveUrl: String) {
        val container = hostContainer ?: return
        val wv = ensureWebView()
        releaseOffscreenHost()
        if (wv.parent !== container) {
            (wv.parent as? ViewGroup)?.removeView(wv)
            container.removeAllViews()
            container.addView(
                wv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        wv.visibility = View.VISIBLE
        wv.alpha = 1f
        val cur = wv.url.orEmpty()
        val alreadyLoadedThisSearch = cur.startsWith("http") && (cur == liveUrl || cur == lastSearchFinalUrl)
        if (liveUrl.startsWith("http") && !alreadyLoadedThisSearch) {
            wv.loadUrl(liveUrl)
        }
    }

    private fun mountWebViewIntoOffscreenHost(wv: WebView) {
        if (isLiveLensVisible && hostContainer != null) {
            mountWebViewIntoVisibleHost("")
            return
        }
        val scratch = offscreenHost ?: FrameLayout(context).also { offscreenHost = it }
        if (wv.parent !== scratch) {
            (wv.parent as? ViewGroup)?.removeView(wv)
            scratch.removeAllViews()
            scratch.addView(
                wv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        wv.visibility = View.VISIBLE
        wv.alpha = 1f
        if (!isOffscreenAttached) {
            val lp = WindowManager.LayoutParams(
                dp(360f),
                dp(640f),
                overlayWindowType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = 0.01f
            }
            try {
                windowManager.addView(scratch, lp)
                isOffscreenAttached = true
            } catch (_: Exception) {
                // Fallback to card host container if overlay addView fails
                val fallback = hostContainer
                if (fallback != null && wv.parent !== fallback) {
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    fallback.removeAllViews()
                    fallback.addView(
                        wv,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
            }
        }
    }

    private fun releaseOffscreenHost() {
        val scratch = offscreenHost
        if (scratch != null && isOffscreenAttached) {
            try {
                windowManager.removeView(scratch)
            } catch (_: Exception) {}
            isOffscreenAttached = false
        }
    }

    private fun ensureWebView(): WebView {
        webView?.let { return it }
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)

        val wv = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.loadsImagesAutomatically = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.userAgentString = MOBILE_CHROME_UA
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cm.setAcceptThirdPartyCookies(this, true)
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                val uri = cachedUploadFileUri
                if (uri != null && filePathCallback != null) {
                    filePathCallback.onReceiveValue(arrayOf(uri))
                    return true
                }
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = filePathCallback
                return false
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val u = url.orEmpty()
                if (u.isBlank() || u == "about:blank") return
                lastSearchFinalUrl = u
                try { CookieManager.getInstance().flush() } catch (_: Exception) {}

                val reqId = activeRequestId
                if (activeCallback == null || reqId == 0) return

                // Check for Google consent, Sign-In, or CAPTCHA wall
                if (u.contains("consent.google.com") || u.contains("/sorry/") || u.contains("accounts.google.com")) {
                    deliverVerificationNeeded(reqId, u)
                    return
                }

                // If on fallback /upload page, try triggering file input click
                if (u.startsWith("https://lens.google.com/upload")) {
                    view?.evaluateJavascript(
                        "(function(){var inp=document.querySelector('input[type=file]');if(inp){inp.click();return 'clicked';}return 'no_input';})();",
                        null
                    )
                    return
                }

                // Poll DOM extraction to catch async AI Mode & lazy-loaded Related Images rendering
                scheduleDomExtractionPolls(reqId, u)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val reqId = activeRequestId
                    if (reqId != 0 && activeCallback != null) {
                        deliverOfflineFallback(
                            reqId,
                            "Lens connection interrupted",
                            activeOcrFallback,
                            activePrompt
                        )
                    }
                }
            }
        }

        webView = wv
        return wv
    }

    private fun startWebViewScrape(reqId: Int, url: String, isUploadFallbackPage: Boolean) {
        val wv = ensureWebView()
        if (isLiveLensVisible) {
            mountWebViewIntoVisibleHost("")
        } else {
            mountWebViewIntoOffscreenHost(wv)
        }
        clearPollRunnables()
        val timeoutMs = if (isUploadFallbackPage) 15_000L else 12_000L
        val timeout = Runnable {
            if (activeRequestId == reqId && activeCallback != null) {
                extractDomSnapshotOnce(reqId, wv.url ?: url, finalAttempt = true)
            }
        }
        scrapeTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, timeoutMs)
        wv.loadUrl(url)
    }

    private fun scheduleDomExtractionPolls(reqId: Int, currentUrl: String) {
        clearPollRunnables()
        val delays = listOf(500L, 1450L, 2700L, 4300L)
        delays.forEachIndexed { idx, delay ->
            val r = Runnable {
                if (activeRequestId != reqId || activeCallback == null) return@Runnable
                if (!isLiveLensVisible && (idx == 1 || idx == 2)) {
                    try {
                        webView?.evaluateJavascript("window.scrollBy(0, 320);", null)
                    } catch (_: Exception) {}
                }
                extractDomSnapshotOnce(reqId, webView?.url ?: currentUrl, finalAttempt = (idx == delays.lastIndex))
            }
            pollRunnables.add(r)
            mainHandler.postDelayed(r, delay)
        }
    }

    private fun extractDomSnapshotOnce(reqId: Int, currentUrl: String, finalAttempt: Boolean) {
        val wv = webView ?: return
        wv.evaluateJavascript(JS_LENS_EXTRACTOR) { rawJson ->
            if (activeRequestId != reqId || activeCallback == null) return@evaluateJavascript
            val parsed = parseJsPayload(rawJson)
            if (parsed == null) {
                if (finalAttempt) {
                    deliverOfflineFallback(reqId, "Unable to parse search DOM", activeOcrFallback, activePrompt)
                }
                return@evaluateJavascript
            }

            if (parsed.optBoolean("needsVerification", false)) {
                deliverVerificationNeeded(reqId, currentUrl)
                return@evaluateJavascript
            }

            val aiText = parsed.optString("aiSummary", "").trim()
            val fullText = parsed.optString("fullInfo", "").trim()
            val imgArr = parsed.optJSONArray("images") ?: JSONArray()
            val images = mutableListOf<RelatedImageItem>()
            for (i in 0 until imgArr.length()) {
                val obj = imgArr.optJSONObject(i) ?: continue
                val thumb = obj.optString("thumbnailUrl", "").trim()
                if (thumb.isBlank()) continue
                images.add(
                    RelatedImageItem(
                        title = obj.optString("title", "Visual Match").ifBlank { "Visual Match" },
                        sourceDomain = obj.optString("sourceDomain", "web").ifBlank { "web" },
                        thumbnailUrl = thumb,
                        targetUrl = obj.optString("targetUrl", currentUrl).ifBlank { currentUrl },
                        badge = obj.optString("badge", "")
                    )
                )
            }

            val hasUsefulContent = aiText.length >= 28 || images.isNotEmpty() || fullText.length >= 40
            if (!hasUsefulContent && !finalAttempt) {
                return@evaluateJavascript
            }

            if (!hasUsefulContent && finalAttempt) {
                deliverOfflineFallback(
                    reqId = reqId,
                    reason = "Live Lens returned minimal DOM — open Live Lens to view or Re-Parse",
                    ocrText = activeOcrFallback,
                    prompt = activePrompt,
                    liveUrl = currentUrl,
                    allowVerify = true
                )
                return@evaluateJavascript
            }

            if (!isLiveLensVisible) {
                try { webView?.evaluateJavascript("window.scrollTo(0, 0);", null) } catch (_: Exception) {}
            }

            val shortSummary = buildConciseSpeechSummary(aiText, images, activeOcrFallback, activePrompt)
            val extended = buildString {
                if (fullText.isNotBlank()) {
                    append(fullText)
                } else if (aiText.isNotBlank()) {
                    append(aiText)
                }
                if (activeOcrFallback.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append("On-Device OCR:\n")
                    append(activeOcrFallback.take(800))
                }
            }.trim()

            val modeLabel = if (activePrompt.isNotBlank() || currentUrl.contains("udm=50")) {
                "Google AI Mode · Visual Search"
            } else {
                "Google Lens · Visual Match"
            }

            lastSearchFinalUrl = currentUrl
            val cb = activeCallback
            cancelPendingCallbacks()
            if (!isLiveLensVisible) {
                releaseOffscreenHost()
            }
            cb?.invoke(
                VisualSearchResult(
                    shortSummary = shortSummary,
                    fullInfo = extended,
                    relatedImages = images,
                    sourceMode = modeLabel,
                    liveLensUrl = currentUrl,
                    needsVerification = false
                )
            )
        }
    }

    private fun deliverVerificationNeeded(reqId: Int, liveUrl: String) {
        if (activeRequestId != reqId) return
        lastSearchFinalUrl = liveUrl
        val cb = activeCallback
        cancelPendingCallbacks()
        if (!isLiveLensVisible) {
            releaseOffscreenHost()
        }
        val ocrPreview = if (activeOcrFallback.isNotBlank()) {
            "Offline OCR detected: " + activeOcrFallback.lineSequence().take(2).joinToString(" · ").take(140)
        } else {
            "Google AI Mode requested a one-time sign-in, consent, or verification check."
        }
        cb?.invoke(
            VisualSearchResult(
                shortSummary = ocrPreview,
                fullInfo = "Tap \"Sign In / Verify Once\" below to complete Google consent or login inside Live Lens, then tap \"Re-Parse Now\" to extract the AI summary immediately without re-cropping.\n\n" +
                    (if (activeOcrFallback.isNotBlank()) "Captured OCR:\n$activeOcrFallback" else ""),
                relatedImages = emptyList(),
                sourceMode = "Verification Needed",
                liveLensUrl = liveUrl,
                needsVerification = true
            )
        )
    }

    private fun deliverOfflineFallback(
        reqId: Int,
        reason: String,
        ocrText: String,
        prompt: String,
        liveUrl: String = "https://lens.google.com/",
        allowVerify: Boolean = false
    ) {
        if (activeRequestId != reqId) return
        lastSearchFinalUrl = liveUrl
        val cb = activeCallback
        cancelPendingCallbacks()
        if (!isLiveLensVisible) {
            releaseOffscreenHost()
        }
        val cleanOcr = ocrText.trim()
        val shortSummary = if (cleanOcr.isNotBlank()) {
            val snippet = cleanOcr.lineSequence().filter { it.isNotBlank() }.take(2).joinToString(" · ").take(180)
            if (prompt.isNotBlank()) {
                "Offline OCR (${prompt.take(36)}): $snippet"
            } else {
                "Offline OCR match: $snippet"
            }
        } else {
            "$reason. Try \"Live Lens\" or \"Lens App\" for visual matches."
        }
        val fullInfo = buildString {
            append("Status: ").append(reason).append("\n")
            if (cleanOcr.isNotBlank()) {
                append("\nExtracted Text (Offline ML Kit OCR):\n").append(cleanOcr)
            }
        }.trim()
        cb?.invoke(
            VisualSearchResult(
                shortSummary = shortSummary,
                fullInfo = fullInfo,
                relatedImages = emptyList(),
                sourceMode = if (allowVerify) "Live Lens Ready" else "Offline OCR Fallback",
                liveLensUrl = liveUrl,
                needsVerification = allowVerify
            )
        )
    }

    private fun cancelPendingCallbacks() {
        activeCallback = null
        clearPollRunnables()
        scrapeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        scrapeTimeoutRunnable = null
    }

    private fun clearPollRunnables() {
        pollRunnables.forEach { mainHandler.removeCallbacks(it) }
        pollRunnables.clear()
    }

    private fun compressCropForLens(bitmap: Bitmap): ByteArray? {
        if (bitmap.isRecycled) return null
        return try {
            val maxDim = 1080
            val w = bitmap.width
            val h = bitmap.height
            val scale = if (max(w, h) > maxDim) maxDim.toFloat() / max(w, h).toFloat() else 1f
            val target = if (scale < 0.99f) {
                Bitmap.createScaledBitmap(
                    bitmap,
                    max(1, (w * scale).toInt()),
                    max(1, (h * scale).toInt()),
                    true
                )
            } else {
                bitmap
            }
            val bos = ByteArrayOutputStream()
            target.compress(Bitmap.CompressFormat.JPEG, 88, bos)
            if (target !== bitmap && !target.isRecycled) {
                target.recycle()
            }
            bos.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private fun saveJpegToCacheFileProvider(jpegBytes: ByteArray): Uri? {
        return try {
            val dir = File(context.cacheDir, "cutouts")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "lens_crop_latest.jpg")
            FileOutputStream(file).use { it.write(jpegBytes) }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (_: Exception) {
            null
        }
    }

    private fun uploadCropToGoogleLensHttp(jpegBytes: ByteArray, origW: Int, origH: Int): String? {
        val boundary = "----FerriteLensBoundary${System.currentTimeMillis()}"
        var conn: HttpURLConnection? = null
        return try {
            val endpoint = URL("https://lens.google.com/v3/upload?hl=en-US&re=df&st=${System.currentTimeMillis()}")
            conn = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                doInput = true
                useCaches = false
                instanceFollowRedirects = false
                connectTimeout = 12_000
                readTimeout = 14_000
                setRequestProperty("User-Agent", MOBILE_CHROME_UA)
                setRequestProperty("Origin", "https://www.google.com")
                setRequestProperty("Referer", "https://www.google.com/")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                val cookie = try {
                    CookieManager.getInstance().getCookie("https://lens.google.com")
                        ?: CookieManager.getInstance().getCookie("https://www.google.com")
                } catch (_: Exception) {
                    null
                }
                if (!cookie.isNullOrBlank()) {
                    setRequestProperty("Cookie", cookie)
                }
            }

            DataOutputStream(conn.outputStream).use { dos ->
                // Part 1: encoded_image
                dos.writeBytes("--$boundary\r\n")
                dos.writeBytes("Content-Disposition: form-data; name=\"encoded_image\"; filename=\"crop.jpg\"\r\n")
                dos.writeBytes("Content-Type: image/jpeg\r\n\r\n")
                dos.write(jpegBytes)
                dos.writeBytes("\r\n")

                // Part 2: processed_image_dimensions
                dos.writeBytes("--$boundary\r\n")
                dos.writeBytes("Content-Disposition: form-data; name=\"processed_image_dimensions\"\r\n\r\n")
                dos.writeBytes("${origW},${origH}\r\n")

                // Part 3: sbisrc
                dos.writeBytes("--$boundary\r\n")
                dos.writeBytes("Content-Disposition: form-data; name=\"sbisrc\"\r\n\r\n")
                dos.writeBytes("cr_1_5_2\r\n")

                dos.writeBytes("--$boundary--\r\n")
                dos.flush()
            }

            val code = conn.responseCode
            val setCookies = conn.headerFields["Set-Cookie"]
            setCookies?.forEach { rawCookie ->
                try { CookieManager.getInstance().setCookie("https://lens.google.com", rawCookie) } catch (_: Exception) {}
            }

            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")?.trim()
                if (!loc.isNullOrBlank()) {
                    return if (loc.startsWith("/")) "https://lens.google.com$loc" else loc
                }
            }

            if (code in 200..299) {
                val html = conn.inputStream.bufferedReader().use { it.readText() }
                val refreshMatch = Regex("url=([^\"' >]+)", RegexOption.IGNORE_CASE).find(html)
                val found = refreshMatch?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
                if (!found.isNullOrBlank() && found.startsWith("http")) {
                    return found
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun appendPromptAndAiMode(baseUrl: String, prompt: String): String {
        val clean = prompt.trim()
        val withQ = if (clean.isNotBlank()) {
            val encoded = URLEncoder.encode(clean, "UTF-8")
            val sep = if (baseUrl.contains("?")) "&" else "?"
            if (baseUrl.contains("&q=") || baseUrl.contains("?q=")) {
                baseUrl.replace(Regex("([?&])q=[^&]*")) { m ->
                    "${m.groupValues[1]}q=$encoded"
                }
            } else {
                "${baseUrl}${sep}q=$encoded"
            }
        } else {
            baseUrl
        }
        val sepUdm = if (withQ.contains("?")) "&" else "?"
        return if (withQ.contains("&udm=") || withQ.contains("?udm=")) {
            withQ.replace(Regex("([?&])udm=[^&]*")) { m ->
                "${m.groupValues[1]}udm=50"
            }
        } else {
            "${withQ}${sepUdm}udm=50"
        }
    }

    private fun parseJsPayload(raw: String?): JSONObject? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val unquoted = if (raw.startsWith("\"") && raw.endsWith("\"")) {
                JSONArray("[$raw]").getString(0)
            } else {
                raw
            }
            JSONObject(unquoted)
        } catch (_: Exception) {
            null
        }
    }

    private fun buildConciseSpeechSummary(
        aiText: String,
        images: List<RelatedImageItem>,
        ocrText: String,
        prompt: String
    ): String {
        val cleaned = aiText.replace(Regex("\\s+"), " ").trim()
        if (cleaned.length >= 24) {
            val sentences = cleaned.split(Regex("(?<=[.!?])\\s+"))
            val top = sentences.take(2).joinToString(" ").trim()
            return if (top.length > 235) top.take(232) + "…" else top
        }
        val firstMatch = images.firstOrNull()
        if (firstMatch != null) {
            val badgeNote = if (firstMatch.badge.isNotBlank()) " (${firstMatch.badge})" else ""
            return "Closest match: ${firstMatch.title}$badgeNote on ${firstMatch.sourceDomain}. Swipe Related Images or Expand Full Info for details."
        }
        if (ocrText.isNotBlank()) {
            val snippet = ocrText.lineSequence().take(2).joinToString(" · ").take(170)
            return if (prompt.isNotBlank()) {
                "Screen text (${prompt.take(28)}): $snippet"
            } else {
                "Detected text: $snippet"
            }
        }
        return "Visual search complete. Swipe Related Images or expand details below."
    }

    private fun decodeSampledBitmap(bytes: ByteArray, maxDim: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            while (opts.outWidth / sample > maxDim * 2 || opts.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        const val GOOGLE_AI_MODE_SIGNIN_URL = "https://www.google.com/search?udm=50&q=hello"

        fun hasGoogleSessionCookies(): Boolean {
            return try {
                val raw = CookieManager.getInstance().getCookie("https://www.google.com").orEmpty()
                if (raw.isBlank()) return false
                listOf("SID=", "HSID=", "SSID=", "SAPISID=", "__Secure-1PSID=", "SOCS=", "CONSENT=").any {
                    raw.contains(it)
                }
            } catch (_: Exception) {
                false
            }
        }

        fun clearGoogleSessionCookies(onCleared: (() -> Unit)? = null) {
            try {
                val cm = CookieManager.getInstance()
                cm.removeAllCookies {
                    try { cm.flush() } catch (_: Exception) {}
                    onCleared?.invoke()
                }
            } catch (_: Exception) {
                onCleared?.invoke()
            }
        }

        private val JS_LENS_EXTRACTOR = """
            (function() {
              try {
                var href = window.location.href || '';
                var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';
                if (
                  href.indexOf('consent.google.com') !== -1 ||
                  href.indexOf('/sorry/') !== -1 ||
                  href.indexOf('accounts.google.com') !== -1 ||
                  bodyText.indexOf('Before you continue to Google') !== -1 ||
                  bodyText.indexOf('Sign in to continue') !== -1
                ) {
                  return JSON.stringify({ needsVerification: true, aiSummary: '', fullInfo: '', images: [] });
                }

                var summaryCandidates = [];
                var selectors = [
                  '[data-al]',
                  '[data-mcpr]',
                  '.LT6XE',
                  '[data-attrid="wa:/description"]',
                  '[data-md="50"] .kno-rdesc span',
                  '.kno-rdesc span',
                  '.WaaZC',
                  '.pWvJNd',
                  '[data-sncf]',
                  '.VwiC3b',
                  '.hgKElc',
                  '[role="heading"]'
                ];
                for (var s = 0; s < selectors.length; s++) {
                  var els = document.querySelectorAll(selectors[s]);
                  for (var i = 0; i < els.length; i++) {
                    var t = (els[i].innerText || '').replace(/\s+/g, ' ').trim();
                    if (t.length >= 26 && t.length <= 750) {
                      if (summaryCandidates.indexOf(t) === -1) summaryCandidates.push(t);
                    }
                    if (summaryCandidates.length >= 6) break;
                  }
                }

                var aiSummary = summaryCandidates[0] || '';
                var fullInfo = summaryCandidates.slice(0, 5).join('\n\n');
                if (!fullInfo && bodyText) {
                  fullInfo = bodyText.split('\n').map(function(l){return l.trim();}).filter(function(l){return l.length > 24;}).slice(0, 8).join('\n');
                  if (!aiSummary) aiSummary = fullInfo.slice(0, 220);
                }

                var images = [];
                var seen = {};
                var imgs = document.querySelectorAll('img');
                for (var k = 0; k < imgs.length; k++) {
                  var img = imgs[k];
                  var srcsetRaw = (img.getAttribute('srcset') || '').split(',')[0] || '';
                  var srcsetUrl = srcsetRaw.trim().split(' ')[0] || '';
                  var src = img.getAttribute('data-iurl') || img.getAttribute('data-src') || img.getAttribute('data-deferred') || img.getAttribute('src') || srcsetUrl || '';
                  if (!src || src.indexOf('gstatic.com/images/branding') !== -1 || src.indexOf('favicon') !== -1 || src.indexOf('googlelogo') !== -1) continue;
                  if (src.indexOf('http') !== 0 && src.indexOf('data:image') !== 0) continue;
                  if (img.complete && img.naturalWidth > 0 && img.naturalHeight > 0 && img.naturalWidth < 40 && img.naturalHeight < 40) continue;
                  if (seen[src]) continue;
                  seen[src] = true;

                  var anchor = img.closest('a');
                  var card = img.closest('[data-ved], li, article, div');
                  var cardText = card ? (card.innerText || '').replace(/\s+/g, ' ').trim() : '';
                  var alt = (img.getAttribute('alt') || '').trim();
                  var title = alt || cardText.slice(0, 56) || 'Visual Match';
                  var targetUrl = anchor ? (anchor.href || href) : href;
                  var domain = 'web';
                  try {
                    if (targetUrl.indexOf('http') === 0) {
                      domain = new URL(targetUrl).hostname.replace(/^www\./, '');
                    }
                  } catch (e) {}
                  var priceMatch = cardText.match(/(\$\s?\d+(?:[.,]\d{2})?|€\s?\d+(?:[.,]\d{2})?|£\s?\d+(?:[.,]\d{2})?)/);
                  var badge = priceMatch ? priceMatch[1] : '';

                  images.push({
                    title: title,
                    sourceDomain: domain,
                    thumbnailUrl: src,
                    targetUrl: targetUrl,
                    badge: badge
                  });
                  if (images.length >= 12) break;
                }

                return JSON.stringify({
                  needsVerification: false,
                  aiSummary: aiSummary,
                  fullInfo: fullInfo,
                  images: images
                });
              } catch (err) {
                return JSON.stringify({ needsVerification: false, aiSummary: '', fullInfo: '', images: [] });
              }
            })();
        """.trimIndent()
    }
}
