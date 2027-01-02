package com.henry.dalapp.network

import com.henry.dalapp.contract.resident.WireDshCommand
import com.henry.dalapp.contract.resident.WireDshRouteReply
import com.henry.dalapp.contract.resident.WireWebGateway

import android.annotation.SuppressLint
import android.net.Uri
import android.view.ViewGroup
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.henry.dalapp.closeWebLayer
import com.henry.dalapp.DshLaunch
import com.henry.dalapp.DshFileDownload
import com.henry.dalapp.R
import com.henry.dalapp.rememberWebStyle
import com.henry.dalapp.ui.components.DeliveredFile
import com.henry.dalapp.ui.components.FileDeliveryDialog
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.screens.LocalDeviceAccess
import com.henry.dalapp.ui.screens.localDevicesAllowed
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl

private class Download(val name: String, val load: suspend () -> DeliveredFile)

private class OtherRoute : Exception()

private fun String?.signedLogin() = this?.toHttpUrlOrNull()?.queryParameterNames?.contains("token") == true

// Android installs one WebView proxy per process. Two retained pages may
// share it only on the same route, and only until the last page is destroyed.
internal class DshWindows {
    private val gate = Mutex()
    private var users = 0
    private var routeId: String? = null
    private var outbound: AndroidProxy.Lease? = null

    private suspend fun reset() {
        try {
            if (outbound != null) applyWebRoute(null)
        } finally {
            outbound?.close()
            outbound = null
            routeId = null
            webWindow.unlock()
        }
    }

    suspend fun display(context: android.content.Context, route: WireWebGateway,
                        show: suspend (AndroidProxy.Lease?) -> Unit) {
        val id = route.routeId
        gate.withLock {
            if (users == 0) {
                webWindow.lock()
                try {
                    if (route is WireWebGateway.Core) {
                        val job = currentCoroutineContext().job
                        withContext(Dispatchers.IO) { outbound = AndroidProxy.acquire(context, route) { !job.isActive } }
                        applyWebRoute(outbound)
                    }
                    routeId = id
                } catch (failure: Throwable) {
                    withContext(NonCancellable) { reset() }
                    throw failure
                }
            }
            if (routeId != id) throw OtherRoute()
            users++
        }
        try {
            show(outbound)
        } finally {
            withContext(NonCancellable) {
                gate.withLock { if (--users == 0) reset() }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun DshPage(resident: AndroidResident, launch: DshLaunch, name: String,
                     windows: DshWindows, visible: Boolean, devices: () -> Unit, login: () -> Unit,
                     back: () -> Unit, cancelPage: () -> Unit, closeOthers: () -> Unit) {
    val context = LocalContext.current
    val root = launch.device.root
    val origin = remember(root) { root.toHttpUrl() }
    val active by rememberUpdatedState(visible)
    var download by remember { mutableStateOf<Download?>(null) }
    var document by remember { mutableStateOf<WebView?>(null) }
    val style = rememberWebStyle(root)
    val currentStyle by rememberUpdatedState(style)
    document?.let { DshNotifications(resident, root, name, it) }
    LaunchedEffect(style) {
        val page = document ?: return@LaunchedEffect
        if (DshFileDownload.trustedDocument(origin, page.url)) page.evaluateJavascript(style, null)
    }
    LaunchedEffect(visible) { if (!visible) download = null }
    if (visible) download?.let { file ->
        FileDeliveryDialog(file.name, file.load) { download = null }
    }
    var view by remember { mutableStateOf<WebView?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var waiting by remember { mutableStateOf(true) }
    var changedRoute by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var permission by remember { mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null) }
    var chooser by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val selected = uris.takeIf { files -> files.isNotEmpty() && files.all { it.externalDocument(context) } }
        chooser?.onReceiveValue(selected?.toTypedArray())
        chooser = null
    }
    fun allowed(url: String) = url.toHttpUrlOrNull()?.let { it.username.isEmpty() && it.password.isEmpty() &&
        it.newBuilder().encodedPath("/").query(null).fragment(null).build().toString() == root } == true
    fun fail(issue: Int) { error = context.getString(issue, root); waiting = false }
    permission?.let { (host, answer) -> LocalDeviceAccess(host, answer) }
    LaunchedEffect(attempt) {
        error = null
        waiting = true
        try {
            suspend fun resolve() = WireDshRouteReply.read(
                resident.dsh(WireDshCommand.Route(root, context.localDevicesAllowed()))
            )
            var target = resolve()
            if (target is WireDshRouteReply.Permission) {
                val reply = CompletableDeferred<Boolean>()
                permission = target.host to reply
                val granted = reply.await()
                permission = null
                if (!granted) { cancelPage(); return@LaunchedEffect }
                target = resolve()
            }
            check(target is WireDshRouteReply.Ok)
            windows.display(context, target.route) { lease ->
                var current: WebView? = null
                try {
                    val page = WebView(context)
                    current = page
                    page.isSaveEnabled = false
                    page.isSaveFromParentEnabled = false
                    page.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowContentAccess = false
                        allowFileAccess = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        cacheMode = WebSettings.LOAD_NO_CACHE
                    }
                    page.webViewClient = object : WebViewClient() {
                        private var pairing = false
                        override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                            if (request.isForMainFrame && request.url.toString().signedLogin()) return true
                            if (allowed(request.url.toString())) return false
                            if (request.isForMainFrame) fail(R.string.web_redirect)
                            return true
                        }
                        override fun onPageStarted(v: WebView, url: String, icon: android.graphics.Bitmap?) {
                            download = null
                            document = null
                            if (!allowed(url)) { v.stopLoading(); fail(R.string.web_redirect) }
                        }
                        override fun onPageFinished(v: WebView, url: String) {
                            if (allowed(url) && v === current) {
                                waiting = false
                                if (v.originalUrl.signedLogin()) v.clearHistory()
                                android.webkit.CookieManager.getInstance().flush()
                                if (pairing) {
                                    pairing = false
                                    v.evaluateJavascript("!!document.querySelector('dsh-device-pairing')") { ok ->
                                        if (ok != "true" && current === v && v.url == root) fail(R.string.web_auth)
                                    }
                                } else if (error == null && DshFileDownload.trustedDocument(origin, v.url)) {
                                    DshFileDownload.observeAnchors(v, origin)
                                    v.evaluateJavascript(currentStyle, null)
                                    document = v
                                }
                            }
                        }
                        override fun onReceivedHttpAuthRequest(v: WebView, handler: HttpAuthHandler, host: String, realm: String) {
                            val proxy = lease
                            if (proxy != null && host == proxy.address.hostString && v.url?.toHttpUrlOrNull()?.host != host)
                                handler.proceed("app", proxy.password)
                            else handler.cancel()
                        }
                        override fun onReceivedError(v: WebView, req: WebResourceRequest, e: WebResourceError) {
                            if (req.isForMainFrame && current === v) fail(when (e.errorCode) {
                                ERROR_HOST_LOOKUP -> R.string.web_lookup_failed
                                ERROR_CONNECT -> R.string.web_connect_failed
                                ERROR_TIMEOUT -> R.string.web_timeout
                                ERROR_IO -> R.string.web_interrupted
                                ERROR_FAILED_SSL_HANDSHAKE -> R.string.web_tls
                                else -> R.string.web_network
                            })
                        }
                        override fun onReceivedHttpError(v: WebView, req: WebResourceRequest, response: WebResourceResponse) {
                            if (req.isForMainFrame && current === v) {
                                waiting = false
                                if (response.statusCode == 401 && req.url.toString() == root) {
                                    pairing = true
                                    return
                                }
                                error = when (response.statusCode) {
                                    401 -> context.getString(R.string.web_auth)
                                    403 -> context.getString(R.string.web_denied)
                                    else -> context.getString(R.string.web_http, response.statusCode)
                                }
                            }
                        }
                        override fun onRenderProcessGone(v: WebView, details: RenderProcessGoneDetail): Boolean {
                            if (current === v) {
                                current = null
                                document = null
                                download = null
                                chooser?.onReceiveValue(null)
                                chooser = null
                                view = null
                                (v.parent as? ViewGroup)?.removeView(v)
                                v.destroy()
                                fail(R.string.web_renderer_note)
                            }
                            return true
                        }
                    }
                    page.webChromeClient = object : WebChromeClient() {
                        override fun onShowFileChooser(v: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                            if (!active || current !== v || chooser != null || !allowed(v.url.orEmpty())) return false
                            chooser = callback
                            try { pick.launch(arrayOf("*/*")) }
                            catch (_: android.content.ActivityNotFoundException) {
                                chooser = null
                                callback.onReceiveValue(null)
                                android.widget.Toast.makeText(context, R.string.ssh_key_picker_missing, android.widget.Toast.LENGTH_LONG).show()
                            }
                            return true
                        }
                    }
                    page.setDownloadListener { url, _, disposition, mime, length ->
                        if (!active || document !== page || download != null) return@setDownloadListener
                        val accepted = DshFileDownload.accepts(origin, page.url, url)
                        val filename = if (accepted) DshFileDownload.suggestedName(disposition) else ""
                        download = Download(filename) {
                            if (!accepted) throw java.io.IOException()
                            DshFileDownload.receive(context, page, origin, url, filename, mime, length) {
                                active && document === page && current === page
                            }
                        }
                    }
                    view = page
                    page.loadUrl(launch.consume())
                    awaitCancellation()
                } finally {
                    document = null
                    download = null
                    chooser?.onReceiveValue(null)
                    chooser = null
                    view = null
                    current?.let {
                        current = null
                        it.stopLoading()
                        (it.parent as? ViewGroup)?.removeView(it)
                        it.destroy()
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: OtherRoute) { waiting = false; changedRoute = true }
        catch (e: Exception) { waiting = false; error = e.webIssue().message(context) }
    }
    if (!visible) return
    if (changedRoute) AlertDialog(onDismissRequest = cancelPage,
        title = { Text(stringResource(R.string.web_replace_title, name)) },
        text = { Text(stringResource(R.string.dsh_route_replace)) },
        confirmButton = { TextButton({ closeOthers(); changedRoute = false; attempt++ }) { Text(stringResource(R.string.web_open)) } },
        dismissButton = { TextButton(cancelPage) { Text(stringResource(R.string.web_cancel)) } })
    val scope = rememberCoroutineScope()
    var closingLayer by remember(document) { mutableStateOf(false) }
    BackHandler {
        val page = view
        val ime = WindowInsetsCompat.Type.ime()
        if (page != null && ViewCompat.getRootWindowInsets(page)?.isVisible(ime) == true) {
            ViewCompat.getWindowInsetsController(page)?.hide(ime)
            return@BackHandler
        }
        if (page != null && document === page && error == null && DshFileDownload.trustedDocument(origin, page.url)) {
            if (closingLayer) return@BackHandler
            closingLayer = true
            val timeout = scope.launch { delay(750); closingLayer = false }
            page.evaluateJavascript(closeWebLayer(root)) { handled ->
                if (timeout.isActive) {
                    timeout.cancel()
                    closingLayer = false
                    if (handled == "false" && active && document === page) devices()
                }
            }
            return@BackHandler
        }
        val history = page?.copyBackForwardList()
        val previous = history?.takeIf { it.currentIndex > 0 }?.let { it.getItemAtIndex(it.currentIndex - 1) }
        if (page != null && previous != null && error == null && !previous.url.signedLogin()
            && !previous.originalUrl.signedLogin() && allowed(previous.url.orEmpty())) page.goBack() else devices()
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(devices, Modifier.weight(1f)) { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            TextButton(login) { Text(stringResource(R.string.web_login)) }
            TextButton(back) { Text(stringResource(R.string.web_local)) }
        }
        if (waiting) LinearProgressIndicator(Modifier.fillMaxWidth())
        val issue = error
        if (issue != null) Column(Modifier.padding(20.dp)) {
            Text(issue)
            Button({ attempt++ }) { Text(stringResource(R.string.web_retry)) }
        } else view?.let { page -> key(page) { AndroidView(factory = { page }, modifier = Modifier.fillMaxSize()) } }
    }
}
