package com.henry.dalapp.feature.chat.browser

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.webkit.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.UUID
import kotlin.coroutines.resume

private const val OFFLINE_POLICY = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; base-uri 'none'; form-action 'none'\">"

internal fun offlineDocument(type: String, source: String): String {
    require(source.isNotBlank() && source.length <= MAX_BROWSER_SOURCE)
    return when (type) {
        "mermaid", "echarts" -> chartHtml(type, source)
        "svg", "html" -> "<!doctype html><meta charset=utf-8>$OFFLINE_POLICY$source"
        else -> error("Unknown offline document type")
    }
}

/** Main-thread handle. Page identifiers never resolve outside their creating tool registry. */
internal class RenderedPage(val view: WebView, val access: BrowserAccess) {
    val id = UUID.randomUUID().toString()
    private val network = BrowserNetwork(access, view.context)
    fun close() = network.close()

    fun checkOrigin() {
        check(BrowserHost.alive(view)) { BrowserCopy.closed }
        check(access.allowsMainFrame(view.url)) { BrowserCopy.changedSite }
    }

    private val events = ArrayDeque<String>()
    private var loading = true
    private var failure: Exception? = null
    val target = BrowserPageTarget(id)
    val revision get() = target.revision
    var blockedNavigations by mutableStateOf(0L)
        private set

    private fun blockSite() {
        blockedNavigations++
        if (loading) { failure = IllegalStateException(BrowserCopy.changedSite); loading = false }
    }

    private fun event(value: String) {
        if (BrowserHost.isManual(view)) return
        if (events.size == 60) events.removeFirst()
        events.addLast(value.take(256))
    }

    fun diagnostics() = buildJsonObject {
        put("kind", "diagnostics"); putJsonArray("items") { events.forEach { add(it) } }
    }

    fun address(): String = if (network.local) "offline" else browserDisplayAddress(view.url)
    fun describe(): JsonObject {
        checkOrigin()
        return buildJsonObject {
            put("page", id); put("address", address()); put("title", view.title.orEmpty().take(300)); put("mode", access.mode.wire)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun load(args: JsonObject) {
        val url = args.str("url")
        val document = if (network.local) withContext(Dispatchers.Default) {
            offlineDocument(args.str("type") ?: "html", requireNotNull(args.str("source")))
        } else null
        BrowserHost.awaitControl(view)
        view.settings.apply {
            // Native DOM inspection uses evaluateJavascript. Static responses carry a no-script CSP.
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            domStorageEnabled = access.mode.native
            mediaPlaybackRequiresUserGesture = true
            loadsImagesAutomatically = args.switch("images", true)
            useWideViewPort = true
            loadWithOverviewMode = true
            if (args.switch("desktop")) {
                userAgentString = userAgentString.replace(Regex("\\(Linux; Android[^)]*\\)"), "(X11; Linux x86_64)").replace(" Mobile", "")
            }
            if (Build.VERSION.SDK_INT >= 33) isAlgorithmicDarkeningAllowed = args.switch("dark")
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val address = request.url.toString()
                if (network.local) return true
                if (request.isForMainFrame && !access.allowsMainFrame(address)) {
                    blockSite()
                    return true
                }
                return try { network.checkUrl(address); false } catch (_: IllegalArgumentException) {
                    val denied = BrowserNetworkException(BrowserNetworkProblem.POLICY)
                    event(denied.message.orEmpty())
                    if (request.isForMainFrame) { failure = denied; loading = false }
                    true
                }
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val origin = request.url.host.orEmpty().take(200)
                view.post { if (BrowserHost.alive(view)) event("${request.method} $origin") }
                return network.intercept(view, request)
            }
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (!access.allowsMainFrame(url)) {
                    blockSite()
                    BrowserHost.close(view)
                    return
                }
                target.navigated(); loading = true; failure = null
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                // History and fragment navigations can commit without onPageStarted.
                target.navigated()
            }
            override fun onPageFinished(view: WebView, url: String?) {
                if (network.local || url == view.url) loading = false
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                val reason = webViewNetworkFailure(error.errorCode)
                event(reason.message.orEmpty())
                if (request.isForMainFrame) { failure = reason; loading = false }
            }
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: android.net.http.SslError) {
                handler.cancel()
                val reason = BrowserNetworkException(BrowserNetworkProblem.TLS)
                event(reason.message.orEmpty())
                // This callback has no main-frame flag; never replace a valid page for a failing subresource.
                if (loading && (error.url == view.url || error.url == view.originalUrl)) {
                    failure = reason
                    loading = false
                }
            }
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                val intercepted = network.localFailure(response.responseHeaders)
                val reason = intercepted ?: BrowserNetworkException(BrowserNetworkProblem.HTTP, response.statusCode)
                event(reason.message.orEmpty())
                if (request.isForMainFrame && (intercepted != null || !access.mode.native)) { failure = reason; loading = false }
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                BrowserHost.close(view, rendererGone = true)
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                event("console ${message.messageLevel()} line ${message.lineNumber()}")
                return true
            }
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onShowFileChooser(webView: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean =
                access.mode.native && BrowserHost.chooseUpload(webView, callback)
            override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                if (BrowserHost.isManual(view)) return false
                result.cancel(); event("alert dismissed"); return true
            }
            override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean = onJsAlert(view, url, message, result)
            override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult): Boolean = onJsAlert(view, url, message, result)
        }
        view.setDownloadListener { _, _, _, _, _ ->
            event("Download requires browser_files")
            if (loading) { failure = IllegalStateException("Use browser_files to download this URL"); loading = false }
        }
        if (document != null) view.loadDataWithBaseURL(CHART_BASE_URL, document, "text/html", "UTF-8", null)
        else {
            val requested = requireNotNull(url)
            val destination = if (access.mode.native) {
                withContext(Dispatchers.IO) { network.checkRemote(requested) }
                browserHttpUrl(requested).toString()
            } else network.prepareInitial(requested, view.settings.userAgentString)
            BrowserHost.awaitControl(view)
            view.loadUrl(destination)
        }
        ready()
        checkOrigin()
        args.str("waitFor")?.let { selector ->
            val result = actDom(view, buildJsonObject { put("action", "wait"); put("selector", selector) })
            check(result["matched"] == JsonPrimitive(true)) { "Requested element did not appear" }
        }
    }

    suspend fun navigate(action: String): JsonObject {
        when (action) {
            "back" -> { check(view.canGoBack()); view.goBack() }
            "forward" -> { check(view.canGoForward()); view.goForward() }
            "reload" -> view.reload()
            else -> error("Unknown navigation")
        }
        // History fragment changes can commit without a new main-frame load.
        delay(100)
        ready()
        return describe()
    }

    suspend fun ready() {
        do {
            BrowserHost.awaitControl(view)
            failure?.let { throw it }
            if (loading) delay(50)
        } while (loading)
        BrowserHost.awaitControl(view)
        failure?.let { throw it }
        suspendCancellableCoroutine { wait ->
            view.postVisualStateCallback(revision, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { if (wait.isActive) wait.resume(Unit) }
            })
        }
        BrowserHost.awaitControl(view)
    }
}
