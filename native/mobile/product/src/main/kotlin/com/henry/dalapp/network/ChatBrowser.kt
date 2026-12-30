package com.henry.dalapp.network

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import com.henry.dalapp.ui.screens.LocalDeviceAccess
import com.henry.dalapp.ui.screens.localDevicesAllowed
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.webkit.*
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.navigation.Route
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private fun JsonObject.field(name: String) = this[name]?.jsonPrimitive?.contentOrNull
private fun JsonObject.flag(name: String) = this[name]?.jsonPrimitive?.booleanOrNull == true

private class Tab(
    val id: String, val assistant: String, val run: Long, val view: WebView,
    val mode: String, val resources: WebResources, val width: Int, val height: Int,
) {
    val online get() = mode == "interactive" || mode == "incognito"
    var revision by mutableLongStateOf(0L)
    var origin by mutableStateOf<String?>(null)
    private var held by mutableStateOf(false)
    var manual: Boolean
        get() = held
        set(value) {
            held = value
            resources.manual = value
        }
    var handoff by mutableStateOf<CompletableDeferred<Boolean>?>(null)
    var changing by mutableStateOf(false)
    var loaded = CompletableDeferred<Unit>()
    var blocked by mutableIntStateOf(0)
    private var disposed = false

    fun address(): String = if (mode == "offline") "offline" else
        view.url?.toHttpUrlOrNull()?.newBuilder()?.query(null)?.fragment(null)?.build()?.toString().orEmpty()

    fun describe() = buildJsonObject {
        put("page", id)
        put("mode", mode)
        put("title", view.title.orEmpty().take(300))
        put("address", address())
    }

    fun visible() = !disposed && view.isAttachedToWindow && view.isShown && view.hasWindowFocus() &&
        view.getGlobalVisibleRect(android.graphics.Rect()) && view.width > 0 && view.height > 0

    fun dispose(rendererGone: Boolean = false) {
        if (disposed) return
        disposed = true
        resources.close()
        loaded.completeExceptionally(if (rendererGone) WebIssue("renderer") else IllegalStateException())
        (view.parent as? ViewGroup)?.removeView(view)
        if (!rendererGone) view.stopLoading()
        view.destroy()
    }
}

private class Transfer(val tab: Tab, val url: String, val picker: ValueCallback<Array<Uri>>) {
    val token = Any()
    private val revision = tab.revision
    var selected by mutableStateOf<List<Uri>?>(null)
    fun valid(current: Tab?) = current === tab && tab.manual &&
        tab.revision == revision && tab.view.url == url
}

internal fun Uri.externalDocument(context: Context): Boolean {
    if (scheme != "content" || !android.provider.DocumentsContract.isDocumentUri(context, this)) return false
    val provider = context.packageManager.resolveContentProvider(authority ?: return false, 0) ?: return false
    return provider.packageName != context.packageName
}

private class BrowserOperation(val id: JsonElement) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<BrowserOperation>
}

private class Window(private val resident: AndroidResident, private val context: Context, private val scope: CoroutineScope) {
    val tabs = mutableStateMapOf<String, Tab>()
    var active by mutableStateOf<Tab?>(null)
    private val requests = mutableStateMapOf<String, JsonObject>()
    val request: JsonObject? get() = requests.values.firstOrNull { it.flag("consent") }
    val busy get() = tabs.isNotEmpty() || requests.isNotEmpty()
    fun running(tab: Tab) = tab.id in requests
    var confirmation by mutableStateOf<CompletableDeferred<String>?>(null)
    var permission by mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null)
    var transfer by mutableStateOf<Transfer?>(null)
    var picker: ((token: Any, multiple: Boolean) -> Boolean)? = null
    fun finishUpload(data: Transfer, approved: Boolean) {
        if (data !== transfer) return
        transfer = null
        val files = data.selected?.takeIf { approved && data.valid(active) }
        data.picker.onReceiveValue(files?.toTypedArray())
    }
    private var token = 0L
    private var appliedRoute: String? = null
    private var outbound: AndroidProxy.Lease? = null
    private suspend fun command(action: String, bytes: ByteArray? = null, fields: JsonObjectBuilder.() -> Unit = {}): JsonElement {
        val operation = currentCoroutineContext()[BrowserOperation]?.id
        return resident.browserCall(action, bytes) {
            put("window", token)
            operation?.let { put("operation", it) }
            fields()
        }
    }

    private fun release(tab: Tab, rendererGone: Boolean = false) {
        transfer?.takeIf { it.tab === tab }?.let { finishUpload(it, false) }
        tabs.remove(tab.id)
        tab.manual = false
        tab.handoff?.complete(false)
        if (active == tab) active = null
        tab.dispose(rendererGone)
    }

    private fun navigated(tab: Tab, address: String?) {
        tab.revision++
        tab.origin = if (tab.mode == "offline") null else address?.origin()
        transfer?.takeIf { it.tab === tab }?.let { finishUpload(it, false) }
    }

    fun gesture(tab: Tab, action: String, file: Transfer? = null) {
        if (tab.changing || tabs[tab.id] !== tab) return
        val seen = tab.revision
        val ticket = requests[tab.id]?.get("operation")
        tab.changing = true
        scope.launch {
            try {
                val result = command(action) {
                    put("assistant", tab.assistant)
                    put("run", tab.run)
                    put("page", tab.id)
                    put("revision", seen)
                    ticket?.let { put("operation", it) }
                }
                if (tabs[tab.id] !== tab) return@launch
                when (action) {
                    "close_page", "close_task" -> result.jsonArray.forEach { id -> tabs[id.jsonPrimitive.content]?.let { release(it) } }
                    "take" -> {
                        check(tab === active && tab.revision == seen && tab.visible())
                        tab.revision = result.jsonPrimitive.long
                        tab.manual = true
                    }
                    "give" -> {
                        tab.manual = false
                        tab.view.clearFocus()
                        tab.handoff?.complete(true)
                        active = null
                    }
                    "upload" -> finishUpload(checkNotNull(file), true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                file?.let { finishUpload(it, false) }
                if ((action == "take" || action == "give") && tabs[tab.id] === tab) release(tab)
                android.widget.Toast.makeText(context, e.webIssue().message(context), android.widget.Toast.LENGTH_SHORT).show()
            } finally {
                tab.changing = false
            }
        }
    }

    private suspend fun resetRoute() {
        try {
            if (outbound != null) applyWebRoute(null)
        } finally {
            outbound?.close()
            outbound = null
            appliedRoute = null
        }
    }

    suspend fun serve(address: Route) {
        token = resident.browserCall("attach") {
            when (address) {
                is Route.Chat -> {
                    put("assistant", address.id)
                    if (address.thread == null) put("audience", "private")
                    else putJsonObject("audience") { put("work", address.thread.id) }
                }
                is Route.Group -> putJsonObject("audience") { put("group", address.room) }
                else -> error("invalid")
            }
        }.jsonPrimitive.long
        try {
            coroutineScope {
                while (currentCoroutineContext().isActive) {
                    if (requests.isEmpty() && appliedRoute != null && tabs.values.none { it.online }) resetRoute()
                    val open = tabs.mapValues { it.value.revision }
                    val running = requests.values.map { it.getValue("operation") }
                    val work = command("next") {
                        putJsonArray("running") { running.forEach { add(it) } }
                        putJsonArray("tabs") { open.keys.forEach { add(it) } }
                        putJsonObject("revisions") { open.forEach { (id, revision) -> put(id, revision) } }
                    } as? JsonObject
                    if (work == null) { delay(250); continue }
                    val closed = work["closed"] as? JsonArray
                    if (closed != null) {
                        closed.forEach { id -> tabs[id.jsonPrimitive.content]?.let { release(it) } }
                        continue
                    }
                    val retired = work["retired"] as? JsonArray
                    if (retired != null) {
                        retired.forEach { retireBrowserProfile(it.jsonPrimitive.content) }
                        continue
                    }
                    val id = work.string("page")
                    // Rust has admitted this operation for this page. Keep its
                    // receipt in the coroutine across WebView callbacks and IO.
                    check(id !in requests)
                    requests[id] = work
                    launch(BrowserOperation(work.getValue("operation"))) {
                        try {
                            withTimeout(280_000) { execute(work) }
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            try {
                                command("finish") { put("failed", true) }
                            } catch (failure: Exception) {
                                if (failure.bindingCode() != "stale") throw failure
                                return@launch
                            }
                            android.widget.Toast.makeText(context, e.webIssue().message(context), android.widget.Toast.LENGTH_SHORT).show()
                        } finally {
                            requests.remove(id)
                            transfer?.takeIf { it.tab.id == id }?.let { finishUpload(it, false) }
                            if (requests.isEmpty()) {
                                permission = null
                                confirmation = null
                            }
                        }
                    }
                }
            }
        } finally {
            tabs.values.toList().forEach { release(it) }
            withContext(NonCancellable) {
                try {
                    command("detach").jsonArray.forEach { retireBrowserProfile(it.jsonPrimitive.content) }
                } finally {
                    resetRoute()
                }
            }
        }
    }

    private suspend fun <T> await(result: CompletableDeferred<T>): T {
        while (!result.isCompleted) {
            command("current")
            delay(200)
        }
        command("current")
        return result.await()
    }

    private suspend fun visible(tab: Tab) {
        withTimeout(5000) {
            while (!tab.visible()) delay(50)
            command("current")
            check(tab.visible())
        }
    }

    private suspend fun runPage(tab: Tab, script: String, waitMs: Long? = null): JsonObject {
        val started = android.os.SystemClock.elapsedRealtime()
        val revision = tab.revision
        val address = if (tab.mode == "offline") "null" else JsonPrimitive(tab.view.url).toString()
        while (true) {
            visible(tab)
            check(revision == tab.revision)
            val raw = withTimeout(8000) {
                val result = CompletableDeferred<String>()
                tab.view.evaluateJavascript("($script)($address)") { result.complete(it ?: "null") }
                await(result)
            }
            require(raw.length <= 256_000)
            val result = Json.parseToJsonElement(raw).jsonObject
            check(result["error"] == null)
            if (waitMs == null || result.flag("matched")) return result
            val left = waitMs - (android.os.SystemClock.elapsedRealtime() - started)
            if (left <= 0) return result
            delay(minOf(150, left))
        }
    }

    private suspend fun execute(work: JsonObject) {
        val args = work.getValue("args").jsonObject
        val id = work.string("page")
        val tool = work.string("tool")
        if (work.flag("download")) {
            val transferRequest = buildJsonObject {
                put("action", "download")
                put("page", id)
                put("window", token)
                put("operation", work.getValue("operation"))
            }
            withContext(Dispatchers.IO) { resident.webResource(transferRequest) }
            return
        }
        if (work.flag("consent")) {
            val answer = CompletableDeferred<String>()
            confirmation = answer
            val selected = await(answer)
            confirmation = null
            check(selected != "deny")
            if (args.flag("privateNetwork") && !context.localDevicesAllowed()) {
                val granted = CompletableDeferred<Boolean>()
                permission = work.getValue("site").jsonObject.string("origin") to granted
                try { check(await(granted)) } finally { permission = null }
            }
            command("allow") { put("remember", selected == "always") }
        }
        command("current")
        val created = work.flag("create")
        val tab = if (created) open(work, args).also { tabs[id] = it } else tabs.getValue(id)
        val blocked = tab.blocked
        var keep = !created
        try {
            check(created || (!tab.manual && tab.revision == work.number("revision")))
            withTimeout(45_000) {
                await(tab.loaded)
                visible(tab)
                if (created && work.field("asset") != null) {
                    withTimeout(5000) {
                        while (true) {
                            val state = runPage(tab, "() => ({state:document.body?.dataset.dalappChart})")
                            if (state.field("state") == "ready") break
                            check(state.field("state") == "pending")
                            delay(30)
                        }
                    }
                }
                if (created) work.field("readyScript")?.let {
                    check(runPage(tab, it, 4000).flag("matched"))
                }
            }
            check(created || tab.revision == work.number("revision"))
            val view = tab.view
            val action = work.field("native")
            val revision = tab.revision
            val result = when {
                tool == "browser_close" -> {
                    release(tab)
                    buildJsonObject { put("closed", id) }
                }
                tool == "browser_capture" -> {
                    val bounds = work.field("script")?.let { runPage(tab, it) }
                    view.capture(args.field("format") == "pdf", bounds, work.getValue("budget").jsonObject, current = {
                        visible(tab)
                        check(tab.revision == revision && tab.blocked == blocked)
                    }) { bytes -> command("finish", bytes) }
                    return
                }
                action == "diagnostics" -> tab.resources.diagnostics()
                action == "handoff" || action == "upload" -> {
                    val returned = CompletableDeferred<Boolean>()
                    tab.handoff = returned
                    try {
                        if (!await(returned)) {
                            command("finish") { put("failed", true) }
                            return
                        }
                    } finally {
                        tab.handoff = null
                        if (tab.manual) release(tab)
                    }
                    buildJsonObject {
                        put("crossSiteNavigationBlocked", tab.blocked != blocked)
                        put("control", "returned")
                        put("page", id)
                        put("address", tab.address())
                    }
                }
                action == "back" || action == "forward" || action == "reload" -> {
                    check(action != "back" || view.canGoBack())
                    check(action != "forward" || view.canGoForward())
                    tab.loaded = CompletableDeferred()
                    when (action) {
                        "back" -> view.goBack()
                        "forward" -> view.goForward()
                        else -> view.reload()
                    }
                    withTimeout(45_000) { await(tab.loaded) }
                    tab.describe()
                }
                tool == "browser_open" -> tab.describe()
                else -> runPage(tab, work.string("script"), work["waitMs"]?.jsonPrimitive?.long)
            }
            check(action == "handoff" || action == "upload" || tab.blocked == blocked)
            val revisionAfter = tab.revision
            command("finish") { put("result", result); put("revision", revisionAfter) }
            keep = tool == "browser_open" || !created
        } finally {
            if (!keep && tabs[id] === tab) release(tab)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun open(work: JsonObject, args: JsonObject): Tab {
        val url = args.field("url")
        val mode = work.string("mode")
        val native = mode == "interactive" || mode == "incognito"
        if (url != null) {
            check(context.checkSelfPermission(android.Manifest.permission.INTERNET) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED)
        }
        if (!profileSupport()) throw WebIssue("profile")
        val resources = WebResources(context, resident, token, work.string("page"), work.field("asset"), url == null)
        val view = WebView(context)
        val tab = Tab(work.string("page"), work.string("assistant"), work.number("run"), view, mode, resources,
            work.number("width").toInt(), work.number("height").toInt())
        try {
            WebViewCompat.setProfile(view, work.string("profile"))
            view.isSaveEnabled = false
            view.isSaveFromParentEnabled = false
            val first = if (url == null) null else {
                val agent = view.settings.userAgentString
                withContext(Dispatchers.IO) { resources.prepare(url, agent) }
            }
            command("current")
            if (native) {
                val config = checkNotNull(first)
                check(config.flag("native"))
                val route = config.string("id")
                if (tabs.values.any { it.online }) check(appliedRoute == route)
                else {
                    resetRoute()
                    if (config.string("mode") != "system") {
                        val job = currentCoroutineContext().job
                        withContext(Dispatchers.IO) {
                            outbound = AndroidProxy.acquire(context, config) { !job.isActive }
                        }
                        applyWebRoute(outbound)
                    }
                    appliedRoute = route
                    command("current")
                }
            }
            view.settings.apply {
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = url == null
                javaScriptEnabled = true
                domStorageEnabled = native
                javaScriptCanOpenWindowsAutomatically = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                mediaPlaybackRequiresUserGesture = true
                setGeolocationEnabled(false)
                useWideViewPort = true
                loadWithOverviewMode = true
                loadsImagesAutomatically = args["images"] != JsonPrimitive(false)
                if (args.flag("desktop")) {
                    userAgentString = userAgentString.replace(Regex("\\(Linux; Android[^)]*\\)"),
                        "(X11; Linux x86_64)").replace(" Mobile", "")
                }
                if (android.os.Build.VERSION.SDK_INT >= 33) isAlgorithmicDarkeningAllowed = args.flag("dark")
            }
            view.webViewClient = object : WebViewClient() {
                override fun onReceivedHttpAuthRequest(v: WebView, handler: HttpAuthHandler, host: String, realm: String) {
                    val lease = outbound
                    if (native && lease != null && host == lease.address.hostString &&
                        v.url?.toHttpUrlOrNull()?.host != host) handler.proceed("app", lease.password)
                    else handler.cancel()
                }
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                    if (url != null && (!request.isForMainFrame || resources.allowsMainFrame(request.url.toString()))) return false
                    tab.blocked++
                    return true
                }
                override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest) = resources.response(request)
                override fun onPageStarted(v: WebView, address: String?, icon: Bitmap?) {
                    // Redirects can bypass shouldOverrideUrlLoading. Never let a
                    // newly committed document inherit control of the old page.
                    if (url != null && (address == null || !resources.allowsMainFrame(address))) {
                        tab.loaded.completeExceptionally(WebIssue("denied"))
                        if (!running(tab) || tab.handoff != null) {
                            android.widget.Toast.makeText(context, R.string.web_address_denied, android.widget.Toast.LENGTH_SHORT).show()
                        }
                        release(tab)
                        return
                    }
                    navigated(tab, address)
                    if (tab.loaded.isCompleted) tab.loaded = CompletableDeferred()
                }
                override fun doUpdateVisitedHistory(v: WebView, address: String?, reload: Boolean) {
                    navigated(tab, address)
                }
                override fun onPageFinished(v: WebView, address: String) {
                    if (url != null && address != v.url) return
                    if (url == null || resources.allowsMainFrame(address)) tab.loaded.complete(Unit)
                    else tab.loaded.completeExceptionally(IllegalStateException())
                }
                override fun onReceivedSslError(v: WebView, handler: SslErrorHandler, error: android.net.http.SslError) {
                    handler.cancel()
                    // A certificate failure on an embedded resource must not
                    // replace the result for the main document.
                    if (error.url == v.url || error.url == v.originalUrl) {
                        tab.loaded.completeExceptionally(WebIssue("web_tls"))
                    }
                }
                override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                    val notify = !running(tab) || tab.handoff != null
                    release(tab, rendererGone = true)
                    if (notify) android.widget.Toast.makeText(context, R.string.web_renderer_gone, android.widget.Toast.LENGTH_SHORT).show()
                    return true
                }
                override fun onReceivedError(v: WebView, request: WebResourceRequest, error: WebResourceError) {
                    resources.event("error " + error.errorCode)
                    if (request.isForMainFrame) tab.loaded.completeExceptionally(WebIssue(when (error.errorCode) {
                        ERROR_HOST_LOOKUP -> "web_dns"
                        ERROR_FAILED_SSL_HANDSHAKE -> "web_tls"
                        ERROR_TIMEOUT -> "web_timeout"
                        ERROR_REDIRECT_LOOP -> "web_redirect"
                        else -> "unavailable"
                    }))
                }
                override fun onReceivedHttpError(v: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    resources.event("HTTP " + response.statusCode)
                    if (request.isForMainFrame) tab.loaded.completeExceptionally(resources.httpFailure(response.statusCode))
                }
            }
            view.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    resources.event("console " + message.messageLevel().name + " line " + message.lineNumber())
                    return true
                }
                override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                    if (resources.manual) return false
                    result.cancel()
                    return true
                }
                override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult) =
                    onJsAlert(view, url, message, result)
                override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult) =
                    onJsAlert(view, url, message, result)
                override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    val address = view.url
                    val multiple = params.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    if ((!multiple && params.mode != FileChooserParams.MODE_OPEN) || active != tab ||
                        !tab.manual || transfer != null || !tab.visible() || address == null ||
                        !resources.allowsMainFrame(address)) {
                        callback.onReceiveValue(null)
                        return true
                    }
                    val data = Transfer(tab, address, callback)
                    transfer = data
                    if (picker?.invoke(data.token, multiple) != true) finishUpload(data, false)
                    return true
                }
            }
            if (url == null) view.loadDataWithBaseURL(work.string("base"), work.string("document"), "text/html", "UTF-8", null)
            else view.loadUrl(if (native) url else checkNotNull(first).string("url"))
            return tab
        } catch (e: Exception) {
            tab.dispose()
            throw e
        }
    }
}

// ProxyController affects the entire process. Finish detaching the old
// window, including its asynchronous override reset, before attaching another.
internal val webWindow = Mutex()

internal suspend fun applyWebRoute(outbound: AndroidProxy.Lease?) {
    check(WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))
    val controller = ProxyController.getInstance()
    val applied = CompletableDeferred<Unit>()
    val executor = java.util.concurrent.Executor { it.run() }
    if (outbound == null) controller.clearProxyOverride(executor) { applied.complete(Unit) }
    else {
        val address = outbound.address
        val config = ProxyConfig.Builder().removeImplicitRules()
            .addProxyRule("http://" + address.hostString + ":" + address.port).build()
        controller.setProxyOverride(config, executor) { applied.complete(Unit) }
    }
    applied.await()
}

private class Viewport(context: Context, val child: WebView, val pageWidth: Int, val pageHeight: Int) :
    ViewGroup(context) {
    var manual = false
        set(value) {
            field = value
            descendantFocusability = if (value) FOCUS_AFTER_DESCENDANTS else FOCUS_BLOCK_DESCENDANTS
            importantForAccessibility = if (value) IMPORTANT_FOR_ACCESSIBILITY_AUTO else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    init {
        manual = false
        (child.parent as? ViewGroup)?.removeView(child)
        addView(child)
    }
    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), MeasureSpec.getSize(h))
        child.measure(MeasureSpec.makeMeasureSpec(pageWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(pageHeight, MeasureSpec.EXACTLY))
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        child.layout(0, 0, pageWidth, pageHeight)
        val scale = minOf(1f, width.toFloat() / pageWidth, height.toFloat() / pageHeight)
        child.pivotX = 0f
        child.pivotY = 0f
        child.scaleX = scale
        child.scaleY = scale
        child.translationX = (width - pageWidth * scale) / 2
    }
    override fun onInterceptTouchEvent(ev: android.view.MotionEvent) = !manual
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: android.view.MotionEvent) = !manual || super.onTouchEvent(event)
}

internal class BrowserExit {
    var busy: () -> Boolean = { false }
    var pending by mutableStateOf<(() -> Unit)?>(null)
        private set
    private var cancelled: () -> Unit = {}
    fun leave(onCancel: () -> Unit = {}, action: () -> Unit) {
        if (!busy()) return action()
        if (pending != null) return onCancel()
        cancelled = onCancel
        pending = action
    }
    fun decide(leave: Boolean) {
        val action = if (leave) pending else cancelled
        pending = null
        cancelled = {}
        action?.invoke()
    }
}

private class BrowserMenu(val window: Window, val names: Map<String, String>) {
    fun name(id: String) = names[id] ?: id
}
private val LocalBrowser = staticCompositionLocalOf<BrowserMenu?> { null }

private fun String.origin() = toHttpUrlOrNull()?.newBuilder()?.encodedPath("/")?.query(null)
    ?.fragment(null)?.build()?.toString()?.removeSuffix("/")

@Composable
internal fun BrowserEntry(onEnter: () -> Unit = {}) {
    val menu = LocalBrowser.current ?: return
    val window = menu.window
    val pages = window.tabs.values.toList()
    if (pages.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    val pending = pages.filter { it.handoff != null && !it.manual }
    Box {
        TextButton(onClick = {
            onEnter()
            if (pages.size == 1 && pending.isNotEmpty()) window.active = pages.first()
            else expanded = true
        }) {
            Column {
                Text(stringResource(if (pending.isEmpty()) R.string.web_tab else R.string.web_pending))
                Text(stringResource(R.string.web_keep_open), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (tabs in pages.groupBy { it.assistant to it.run }.values) {
                val first = tabs.first()
                val who = menu.name(first.assistant)
                for (tab in tabs) {
                    DropdownMenuItem(text = {
                        Column {
                            Text(who, style = MaterialTheme.typography.labelMedium)
                            Text(stringResource(R.string.web_page_number, tab.id))
                            if (tab in pending) Text(stringResource(R.string.web_pending), color = MaterialTheme.colorScheme.primary)
                            Text(tab.origin ?: stringResource(if (tab.mode == "offline") R.string.web_offline_preview else R.string.web_tab), style = MaterialTheme.typography.bodySmall)
                        }
                    }, onClick = {
                        expanded = false
                        window.active = tab
                    })
                }
                if (tabs.size > 1) DropdownMenuItem(text = {
                    Column {
                        Text(who, style = MaterialTheme.typography.labelMedium)
                        Text(stringResource(R.string.web_close_task))
                    }
                }, onClick = {
                    expanded = false
                    window.gesture(first, "close_task")
                })
            }
        }
    }
}

@Composable
internal fun ChatBrowser(
    resident: AndroidResident, address: Route, names: Map<String, String>, exit: BrowserExit,
    content: @Composable () -> Unit,
) {
    if (address !is Route.Chat && (address !is Route.Group || address.room == null)) {
        content()
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val window = remember(address, resident) { Window(resident, context, scope) }
    val menu = remember(window, names) { BrowserMenu(window, names) }
    SideEffect { exit.busy = { window.busy } }
    val lifecycle = LocalLifecycleOwner.current
    var picking by remember { mutableStateOf<Any?>(null) }
    fun selected(uris: List<Uri>) {
        val token = picking
        picking = null
        window.transfer?.takeIf { it.token === token }?.let { pending ->
            if (uris.isNotEmpty() && pending.valid(window.active) && uris.all { it.externalDocument(context) }) {
                pending.selected = uris
            } else window.finishUpload(pending, false)
        }
    }
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { selected(listOfNotNull(it)) }
    val pickMany = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), ::selected)
    SideEffect {
        window.picker = { token, multiple ->
            if (picking != null) false else try {
                picking = token
                if (multiple) pickMany.launch(arrayOf("*/*")) else pickOne.launch(arrayOf("*/*"))
                true
            } catch (_: android.content.ActivityNotFoundException) {
                picking = null
                android.widget.Toast.makeText(context, R.string.web_task_failed, android.widget.Toast.LENGTH_SHORT).show()
                false
            }
        }
    }
    LaunchedEffect(window, lifecycle) {
        combine(lifecycle.lifecycle.currentStateFlow, snapshotFlow { window.transfer != null || window.permission != null }) { state, systemDialog ->
            state.isAtLeast(Lifecycle.State.STARTED) || (systemDialog && state == Lifecycle.State.CREATED)
        }.distinctUntilChanged().collectLatest { attached ->
            if (!attached) return@collectLatest
            try { webWindow.withLock { window.serve(address) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                android.widget.Toast.makeText(context, R.string.web_task_failed, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    exit.pending?.let {
        AlertDialog(onDismissRequest = { exit.decide(false) },
            title = { Text(stringResource(R.string.web_exit)) },
            confirmButton = { TextButton(onClick = {
                exit.decide(true)
            }) { Text(stringResource(R.string.web_leave)) } },
            dismissButton = { TextButton(onClick = { exit.decide(false) }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
    window.permission?.let { (host, answer) -> LocalDeviceAccess(host, answer) }
    val operation = window.request
    val who = operation?.string("assistant")?.let(menu::name).orEmpty()
    val ask = window.confirmation
    if (ask != null && operation != null) {
        val origin = operation.getValue("site").jsonObject.string("origin")
        AlertDialog(
            onDismissRequest = { ask.complete("deny") },
            title = { Text(who) },
            text = {
                Column {
                    Text(origin)
                    Text(if (operation.flag("shared")) stringResource(R.string.browser_confirm_network, origin)
                    else stringResource(R.string.browser_confirm_incognito))
                    if (operation.getValue("args").jsonObject.flag("privateNetwork")) Text(stringResource(R.string.browser_confirm_private))
                    Text(stringResource(R.string.browser_confirm_native))
                }
            },
            confirmButton = {
                Column {
                    TextButton(onClick = { ask.complete("once") }) { Text(stringResource(R.string.web_once)) }
                    if (operation.flag("rememberable")) TextButton(onClick = { ask.complete("always") }) {
                        Text(stringResource(R.string.browser_always_allow))
                    }
                }
            },
            dismissButton = { TextButton(onClick = { ask.complete("deny") }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
    val current = window.active
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalBrowser provides menu) {
            Surface(Modifier.fillMaxSize().then(if (current != null)
                Modifier.clearAndSetSemantics { hideFromAccessibility() } else Modifier)) { content() }
        }
        // Keep a stable AndroidView for each running page under the chat.
        // Showing a tab only changes stacking, never its document or identity.
        Column(Modifier.fillMaxSize().zIndex(if (current == null) -1f else 1f)
            .background(MaterialTheme.colorScheme.surface).safeDrawingPadding()) {
            if (current != null) key(current.id) {
                BrowserToolbar(window, current, menu.name(current.assistant))
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                for (tab in window.tabs.values.filter { it === current || window.running(it) }) key(tab.id) {
                    AndroidView(factory = { Viewport(it, tab.view, tab.width, tab.height) },
                        modifier = Modifier.fillMaxSize().zIndex(if (tab === current) 1f else 0f),
                        update = { it.manual = tab === current && tab.manual && !tab.changing })
                }
            }
        }
    }
    window.transfer?.let { data ->
        if (data.selected == null) return@let
        AlertDialog(onDismissRequest = { window.finishUpload(data, false) },
            title = { Text(stringResource(R.string.web_upload)) },
            text = {
                Column {
                    Text(menu.name(data.tab.assistant), style = MaterialTheme.typography.titleSmall)
                    Text(data.url.origin().orEmpty())
                }
            },
            confirmButton = { TextButton(
                onClick = { window.gesture(data.tab, "upload", data) },
                enabled = data.valid(current) && !data.tab.changing
            ) { Text(stringResource(R.string.web_upload_allow)) } },
            dismissButton = { TextButton(onClick = { window.finishUpload(data, false) }) {
                Text(stringResource(android.R.string.cancel))
            } },
        )
    }
}

@Composable
private fun BrowserToolbar(window: Window, tab: Tab, who: String) {
    val waiting = tab.handoff
    val ready = !tab.changing && window.transfer == null
    val working = window.running(tab) && waiting == null
    fun back() {
        if (tab.manual) window.gesture(tab, "close_page") else window.active = null
    }
    BackHandler { if (ready) back() }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Text(who, style = MaterialTheme.typography.labelLarge)
        Text(tab.origin ?: stringResource(if (tab.mode == "offline") R.string.web_offline_preview else R.string.web_tab))
        if (tab.blocked > 0) Text(stringResource(R.string.web_cross_origin),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (tab.manual || waiting != null) Text(stringResource(R.string.web_warning), style = MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = ::back, enabled = ready) {
                Text(stringResource(if (tab.manual) R.string.web_stop else R.string.web_back))
            }
            when {
                tab.manual -> TextButton(onClick = {
                    if (tab.visible()) window.gesture(tab, "give")
                }, enabled = ready) { Text(stringResource(R.string.web_return)) }
                waiting != null -> TextButton(onClick = {
                    waiting.complete(false)
                    window.active = null
                }, enabled = ready) { Text(stringResource(R.string.web_decline)) }
                working -> Text(stringResource(R.string.web_working), style = MaterialTheme.typography.bodySmall)
                else -> TextButton(onClick = { window.gesture(tab, "close_page") }, enabled = ready) {
                    Text(stringResource(R.string.web_stop))
                }
            }
            if (tab.online && !tab.manual) TextButton(onClick = {
                if (tab.visible()) window.gesture(tab, "take")
            }, enabled = ready && !working && tab.origin != null) { Text(stringResource(R.string.web_hold)) }
        }
    }
}
