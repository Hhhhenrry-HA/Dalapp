package com.henry.dalapp

import android.annotation.SuppressLint
import android.view.View
import android.view.GestureDetector
import android.view.MotionEvent
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.view.ViewGroup.LayoutParams
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.henry.dalapp.feature.environment.deviceNetworkReady
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun DevicePage(
    store: WebDeviceStore, device: WebDevice, launch: WebLaunch, visible: Boolean, online: Boolean?,
    switch: () -> Unit, backToLocal: () -> Unit, notifications: TaskNotifications,
    notice: TaskNotificationTarget.Remote?, onVisibleNotice: (TaskNotificationTarget.Remote) -> Unit,
    login: () -> Unit,
) {
    val ready = deviceNetworkReady(launch.address.host, visible) {
        // Do not retain a cancelled login link in the device switcher.
        launch.takeUrl()
        switch()
    }
    if (!ready) return
    val networkEpoch = dshNetworkEpoch.intValue
    var state by remember(networkEpoch) { mutableStateOf<DeviceDocumentState>(DeviceDocumentState.Loading) }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var menu by remember { mutableStateOf(false) }
    var showRecovery by remember { mutableStateOf(false) }
    var confirmReopen by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    var browser by remember(networkEpoch) { mutableStateOf<DeviceWebView?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    var release by remember(networkEpoch) { mutableStateOf<String?>(null) }
    var readyPage by remember { mutableIntStateOf(0) }
    var hadPage by remember { mutableStateOf(false) }
    // Capture before takeUrl consumes a single-use login link; it must never gain retry eligibility.
    val plainLaunch = remember { !launch.hasToken }
    var automaticRetries by remember { mutableIntStateOf(0) }
    var resumed by remember { mutableStateOf(false) }
    androidx.lifecycle.compose.LifecycleResumeEffect(visible) {
        resumed = visible
        onPauseOrDispose { resumed = false }
    }
    // A declined network permission must leave the notification available for an explicit retry.
    LaunchedEffect(notice, visible, resumed) {
        if (notice != null && visible && resumed) onVisibleNotice(notice)
    }
    LaunchedEffect(state, generation, visible, resumed, online, hadPage) {
        val failure = state as? DeviceDocumentState.Failed ?: return@LaunchedEffect
        val wait = failure.reconnectDelayMillis ?: return@LaunchedEffect
        if (!canReconnectInitialRoot(plainLaunch, hadPage, visible, resumed, online, automaticRetries)) return@LaunchedEffect
        kotlinx.coroutines.delay(wait)
        automaticRetries++
        release = null
        state = DeviceDocumentState.Loading
        generation++
    }
    var slow by remember { mutableStateOf(false) }
    var interrupted by remember { mutableStateOf(false) }
    LaunchedEffect(online, hadPage) {
        if (online == false && hadPage) interrupted = true
    }
    LaunchedEffect(state, generation) {
        slow = false
        if (state == DeviceDocumentState.Loading) {
            kotlinx.coroutines.delay(10_000)
            slow = true
        }
    }
    val manager = key(browser, release) {
        val scope = rememberCoroutineScope()
        remember {
            val view = browser
            val version = release
            if (view == null || version == null) null else {
                val catalog = context.resources.openRawResource(R.raw.dalapp_catalog).bufferedReader().use { AddonCatalog.parse(it.readText()) }
                AddonManager(scope, store, device, AddonRemote(view, launch.root, version), catalog)
            }
        }
    }
    val displayed = state == DeviceDocumentState.Displayed
    val alertsEnabled by notifications.enabled.collectAsState()
    val alertsPermitted by notifications.permission.collectAsState()
    val alertDocument = browser?.takeIf { displayed && release != null && it.usable }
    if (alertDocument != null && alertsEnabled && alertsPermitted) {
        DisposableEffect(alertDocument, readyPage, notifications) {
            val port = RemoteTaskPort(alertDocument, launch.root, notifications)
            onDispose { port.close() }
        }
    }
    LaunchedEffect(manager, readyPage, visible, displayed) {
        if (visible && displayed && manager?.busy == false) manager.onVisible(readyPage)
    }
    fun reopen() {
        keyboard?.hide()
        release = null
        state = DeviceDocumentState.Loading
        generation++
    }
    fun requestReopen() {
        if (hadPage && state != DeviceDocumentState.RendererGone) confirmReopen = true else reopen()
    }
    if (visible && displayed && manager?.shown == true) AddonPanel(device, manager, ::requestReopen)
    fun leaveComposer() {
        browser?.takeIf { it.usable }?.evaluateJavascript("document.activeElement?.closest('[data-composer-input]')?.blur()", null)
        keyboard?.hide()
    }
    val currentVisible by rememberUpdatedState(visible)
    val currentSwitch by rememberUpdatedState(switch)
    var handlingBack by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    BackHandler(enabled = visible && !menu && !showRecovery && !confirmReopen) {
        val view = browser
        val ime = WindowInsetsCompat.Type.ime()
        if (view != null && view.usable && ViewCompat.getRootWindowInsets(view)?.isVisible(ime) == true) {
            ViewCompat.getWindowInsetsController(view)?.hide(ime)
        } else if (!handlingBack) {
            if (!displayed || view == null || !view.usable) {
                leaveComposer()
                switch()
            } else {
                handlingBack = true
                val fallback = scope.launch {
                    kotlinx.coroutines.delay(750)
                    handlingBack = false
                }
                view.evaluateJavascript(CLOSE_WEB_LAYER) { handled ->
                    if (fallback.isActive) {
                        fallback.cancel()
                        handlingBack = false
                        if (handled == "false" && currentVisible && !menu && browser === view && view.usable) {
                            leaveComposer()
                            currentSwitch()
                        }
                    }
                }
            }
        }
    }
    if (visible && showRecovery) {
        AlertDialog(onDismissRequest = { showRecovery = false },
            title = { Text(stringResource(R.string.web_recovery_title)) },
            text = { Text(stringResource(R.string.web_recovery_note)) },
            confirmButton = { TextButton(onClick = { showRecovery = false; interrupted = false }) {
                Text(stringResource(R.string.web_back_to_page))
            } },
            dismissButton = { TextButton(enabled = online != false, onClick = { showRecovery = false; requestReopen() }) {
                Text(stringResource(R.string.web_reopen))
            } })
    }
    if (visible && confirmReopen) {
        AlertDialog(onDismissRequest = { confirmReopen = false },
            title = { Text(stringResource(R.string.web_reopen_title)) },
            text = { Text(stringResource(R.string.web_reopen_note)) },
            confirmButton = { TextButton(onClick = { confirmReopen = false; reopen() }) { Text(stringResource(R.string.web_reopen)) } },
            dismissButton = { TextButton(onClick = { confirmReopen = false }) { Text(stringResource(R.string.web_cancel)) } })
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Leave the chat's input reachable in landscape while the keyboard is open.
        val showDeviceBar = maxHeight >= 230.dp
        Column(Modifier.fillMaxSize()) {
            if (visible && showDeviceBar) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { leaveComposer(); switch() }, modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp)) {
                        Text(device.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(Icons.Rounded.KeyboardArrowDown, stringResource(R.string.web_switch))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (displayed && manager?.needsAttention == true) {
                            TextButton(onClick = { leaveComposer(); manager.open(optional = false) },
                                modifier = Modifier.heightIn(min = 48.dp)) {
                                Icon(Icons.Rounded.Info, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.addon_title), style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        Box {
                            IconButton(onClick = {
                                leaveComposer()
                                menu = true
                            }, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.web_more)) }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.web_local)) }, onClick = { menu = false; backToLocal() })
                                DropdownMenuItem(text = { Text(stringResource(R.string.web_recovery_title)) }, onClick = { menu = false; showRecovery = true })
                                DropdownMenuItem(text = { Text(stringResource(R.string.addon_title)) }, enabled = displayed && manager != null,
                                    onClick = { menu = false; manager?.open(optional = false) })
                                DropdownMenuItem(text = { Text(stringResource(R.string.addon_optional)) }, enabled = displayed && manager != null,
                                    onClick = { menu = false; manager?.open(optional = true) })
                                DropdownMenuItem(text = { Text(stringResource(R.string.web_login)) }, onClick = { menu = false; login() })
                            }
                        }
                    }
                }
                if (displayed && (online == false || interrupted)) {
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                        TextButton(onClick = { leaveComposer(); showRecovery = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(stringResource(if (online == false) R.string.web_offline else R.string.web_network_restored))
                        }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val failure = state as? DeviceDocumentState.Failed
                if (state != DeviceDocumentState.RendererGone) key(generation, networkEpoch) {
                    val attempt = generation
                    WebDocument(launch, visible && failure == null,
                        allowReconnect = plainLaunch && !hadPage, retries = automaticRetries,
                        committed = { if (generation == attempt) hadPage = true }, attach = { view ->
                        if (generation == attempt) browser = view
                    }, status = { update ->
                        if (generation == attempt) {
                            state = update
                            if (update == DeviceDocumentState.Displayed) hadPage = true else release = null
                        }
                    }, ready = { version ->
                        if (generation == attempt && state == DeviceDocumentState.Displayed) {
                            release = version
                            if (version != null) readyPage++
                        }
                    })
                }
                if (visible) when (val current = state) {
                    is DeviceDocumentState.Failed, DeviceDocumentState.RendererGone ->
                        ConnectionProblem(device, current, online != false, ::requestReopen, login, switch)
                    DeviceDocumentState.Loading -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (slow || online == false) ConnectionProblem(device, current, online != false, ::requestReopen, login, switch)
                    }
                    DeviceDocumentState.Displayed -> Unit
                }
            }
        }
    }
}

// DSH views are in-page state, even when a workspace fills the screen. Use
// their own dismiss actions to preserve the current session and its open tabs.
private const val CLOSE_WEB_LAYER = """(() => {
  if (!window.__DSH_BOOT__) return false;
  const visible = el => el.getClientRects().length > 0 &&
    getComputedStyle(el).visibility === 'visible' && !el.closest('[inert], [hidden]');
  const click = (selector, root = document) => {
    const target = Array.from(root.querySelectorAll(selector)).find(el =>
      visible(el) && !el.closest('[aria-hidden="true"]') && !el.disabled);
    if (!target) return false;
    target.click();
    return true;
  };
  const layers = document.querySelectorAll('[role="dialog"], [role="menu"], [role="listbox"], [aria-modal="true"]');
  if (Array.from(layers).some(el => visible(el) && !el.closest('[aria-hidden="true"]') &&
    !el.matches('[data-shortcut-modal="sidebar"]'))) {
    (document.activeElement || document.body).dispatchEvent(new KeyboardEvent('keydown', {
      key: 'Escape', code: 'Escape', bubbles: true, cancelable: true
    }));
    return true;
  }
  const mask = document.querySelector('[data-sidebar-drawer]:not([data-sidebar-collapsed]) [data-sidebar-mask]');
  if (mask && visible(mask)) { mask.click(); return true; }
  if (click('[data-dockkit-float-active] [data-dockkit-float-close]')) return true;
  if (click('[data-dockkit-float] [data-dockkit-float-close]')) return true;
  if (click('[data-session-panel-toggle][aria-expanded="true"]')) return true;
  if (click('button[data-dalapp-options][aria-expanded="true"]')) return true;
  click('[data-sidebar-right-open] [data-sidebar-right-toggle]');
  // At the DSH session root, Back leaves the device and its composer in place.
  return true;
})()"""

@Composable
private fun ConnectionProblem(device: WebDevice, state: DeviceDocumentState, canReconnect: Boolean, retry: () -> Unit, login: () -> Unit, leave: () -> Unit) {
    val status = (state as? DeviceDocumentState.Failed)?.status
    val reconnectWait = (state as? DeviceDocumentState.Failed)?.reconnectDelayMillis
    val detail = when {
        reconnectWait != null && canReconnect -> stringResource(R.string.web_reconnecting_note)
        state == DeviceDocumentState.RendererGone -> stringResource(R.string.web_renderer_note)
        !canReconnect -> stringResource(R.string.web_offline_note)
        state == DeviceDocumentState.Loading -> stringResource(R.string.web_slow_note)
        status == 401 -> stringResource(R.string.web_auth)
        status == 403 -> stringResource(R.string.web_denied)
        status == WebViewClient.ERROR_HOST_LOOKUP -> stringResource(R.string.web_lookup_failed)
        status == WebViewClient.ERROR_CONNECT -> stringResource(R.string.web_connect_failed, device.root)
        status == WebViewClient.ERROR_TIMEOUT -> stringResource(R.string.web_timeout, device.root)
        status == WebViewClient.ERROR_IO -> stringResource(R.string.web_interrupted)
        status == WebViewClient.ERROR_PROXY_AUTHENTICATION || status == 407 -> stringResource(R.string.web_proxy_auth)
        status == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> stringResource(R.string.web_tls)
        status == WebViewClient.ERROR_REDIRECT_LOOP -> stringResource(R.string.web_redirect)
        status != null && status in 400..599 -> stringResource(R.string.web_http, status)
        else -> stringResource(R.string.web_network)
    }
    val title = when (state) {
        DeviceDocumentState.RendererGone -> stringResource(R.string.web_renderer_title, device.name)
        DeviceDocumentState.Loading -> stringResource(R.string.web_connecting_device, device.name)
        is DeviceDocumentState.Failed -> if (reconnectWait != null && canReconnect) {
            stringResource(R.string.web_reconnecting_device, device.name)
        } else stringResource(R.string.web_failed, device.name)
        else -> stringResource(R.string.web_failed, device.name)
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(Icons.Rounded.CloudOff, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(18.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(detail, Modifier.padding(vertical = 12.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (status == 401 && canReconnect) {
                Button(onClick = login, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.web_login)) }
                TextButton(onClick = retry, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.web_retry)) }
            } else {
                Button(onClick = retry, enabled = canReconnect, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(if (state == DeviceDocumentState.RendererGone) R.string.web_reopen else R.string.web_retry))
                }
                if (status == 403 && canReconnect) TextButton(onClick = login, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.web_login))
                }
            }
            TextButton(onClick = leave, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.web_title)) }
        }
    }
}

private val dshNetworkViews = mutableSetOf<DeviceWebView>()
private val dshNetworkEpoch = mutableIntStateOf(0)

/** Main-thread barrier: stop and destroy before the proxy is changed. The epoch recreates the Compose host. */
fun retireDshNetworkPages() {
    check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
    var failure: RuntimeException? = null
    dshNetworkViews.toList().forEach { view ->
        try { view.releaseDocument() } catch (error: RuntimeException) {
            if (failure == null) failure = error else failure?.addSuppressed(error)
        }
    }
    dshNetworkEpoch.intValue++
    failure?.let { throw it }
}

private class DeviceWebView(context: android.content.Context) : WebView(context) {
    var rendererGone = false
    var released = false
        private set
    val usable get() = !rendererGone && !released

    fun releaseDocument() {
        if (released) return
        released = true
        dshNetworkViews.remove(this)
        try {
            if (!rendererGone) {
                settings.blockNetworkLoads = true
                stopLoading()
            }
        } finally {
            // stopLoading does not end an existing WebSocket. Detach before synchronous destruction.
            (parent as? android.view.ViewGroup)?.removeView(this)
            destroy()
        }
    }
}

private data class DeviceDownload(
    val name: String,
    val load: suspend () -> com.henry.dalapp.ui.components.DeliveredFile,
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebDocument(
    launch: WebLaunch, visible: Boolean, allowReconnect: Boolean, retries: Int, committed: () -> Unit,
    attach: (DeviceWebView?) -> Unit, status: (DeviceDocumentState) -> Unit, ready: (String?) -> Unit,
) {
    val routeReady by com.henry.dalapp.network.NetworkManager.webReady.collectAsState()
    if (!routeReady) {
        val network by com.henry.dalapp.network.NetworkManager.state.collectAsState()
        network.error?.let { Text(it) }
        return
    }
    val chooser = rememberDocumentChooser()
    val scope = rememberCoroutineScope()
    val style = rememberWebStyle()
    val currentStyle by rememberUpdatedState(style)
    var document by remember { mutableStateOf<DeviceWebView?>(null) }
    val currentVisible by rememberUpdatedState(visible)
    var download by remember { mutableStateOf<DeviceDownload?>(null) }
    if (visible) download?.let { request ->
        com.henry.dalapp.ui.components.FileDeliveryDialog(request.name, request.load) { download = null }
    }
    LaunchedEffect(visible) { if (!visible) download = null }
    LaunchedEffect(document, style) { document?.takeIf { it.usable }?.applyWebStyle(launch.root, style) }
    AndroidView(modifier = Modifier.fillMaxSize().clipToBounds(), factory = { context ->
        val root = launch.address
        val initialUrl = launch.takeUrl()
        val reconnect = InitialRootReconnect(launch.root, initialUrl,
            hasCredentials = !allowReconnect)
        DeviceWebView(context).apply {
            val documentView = this
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
            }
            observeToolTaps(launch.root)
            webChromeClient = chooser
            setDownloadListener { target, _, disposition, mime, length ->
                if (!currentVisible || !documentView.usable || download != null) return@setDownloadListener
                val accepted = DshFileDownload.accepts(root, documentView.url, target)
                val name = if (accepted) DshFileDownload.suggestedName(disposition) else ""
                download = DeviceDownload(name) {
                    if (!accepted) throw java.io.IOException()
                    DshFileDownload.receive(context, documentView, root, target, name, mime, length) {
                        currentVisible && documentView.usable
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                private var navigation = 0
                private var checkPairing = false
                private var failed = false

                private fun fail(code: Int, request: WebResourceRequest? = null, headers: Map<String, String> = emptyMap()) {
                    if (!documentView.usable || failed) return
                    val wait = request?.let {
                        reconnect.delayMillis(code, it.url.toString(), it.method, it.isRedirect,
                            it.requestHeaders.orEmpty(), headers, retries, System.currentTimeMillis())
                    }
                    reconnect.disable()
                    failed = true
                    status(DeviceDocumentState.Failed(code, wait))
                }

                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    // Chromium can report the HTTP response before the first page-start callback.
                    // A failed view stays failed until Retry (manual or bounded initial-root recovery).
                    if (!documentView.usable || failed) return
                    reconnect.pageStarted(url)
                    navigation++
                    status(DeviceDocumentState.Loading)
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!documentView.usable) return true
                    if (request.isForMainFrame) reconnect.disable()
                    val url = request.url.toString().toHttpUrlOrNull()
                    val blocked = url == null || url.scheme != root.scheme || url.host != root.host || url.port != root.port ||
                        url.username.isNotEmpty() || url.password.isNotEmpty()
                    if (blocked && request.isRedirect && request.isForMainFrame) fail(ERROR_REDIRECT_LOOP)
                    return blocked
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) fail(error.errorCode, request)
                }
                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (!request.isForMainFrame || !documentView.usable) return
                    // DSH serves its interactive pairing page at the unauthenticated root with HTTP 401.
                    if (response.statusCode == 401 && request.url.toString() == launch.root) {
                        reconnect.disable()
                        checkPairing = true
                    } else fail(response.statusCode, request, response.responseHeaders.orEmpty())
                }
                override fun onPageCommitVisible(view: WebView, url: String) {
                    if (!documentView.usable || failed) return
                    reconnect.disable()
                    committed()
                }
                override fun onPageFinished(view: WebView, url: String) {
                    val documentUrl = url.substringBefore('#')
                    if (!documentView.usable || failed || view.url?.substringBefore('#') != documentUrl) return
                    reconnect.disable()
                    view.clearHistory()
                    val attempt = navigation
                    fun isCurrent() = documentView.usable && !failed && navigation == attempt &&
                        view.url?.substringBefore('#') == documentUrl
                    if (checkPairing) {
                        checkPairing = false
                        view.evaluateJavascript("!!document.querySelector('dsh-device-pairing')") { pairingPage ->
                            if (isCurrent()) {
                                if (pairingPage == "true") status(DeviceDocumentState.Displayed) else fail(401)
                            }
                        }
                        return
                    }
                    status(DeviceDocumentState.Displayed)
                    if (url.substringBefore('#') != launch.root) return
                    DshFileDownload.observeAnchors(view, root)
                    view.evaluateJavascript("window.__DSH_BOOT__?.release?.version || null") { result ->
                        if (isCurrent() && result?.startsWith('"') == true) {
                            ready(result.trim('"').takeIf { it.length in 1..64 })
                        }
                    }
                    if (document === view) view.applyWebStyle(launch.root, currentStyle)
                    else document = documentView
                    // Persist the host's cookie before an immediate process stop after sign-in.
                    scope.launch(Dispatchers.IO) { CookieManager.getInstance().flush() }
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    documentView.rendererGone = true
                    if (!documentView.released) status(DeviceDocumentState.RendererGone)
                    return true
                }
            }
            dshNetworkViews.add(this)
            try {
                attach(this)
                loadUrl(initialUrl)
            } catch (error: Throwable) {
                releaseDocument()
                throw error
            }
        }
    }, update = { view ->
        if (view.usable) {
            view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            if (!visible) view.clearFocus()
        }
    }, onRelease = { view ->
        document = null
        attach(null)
        view.releaseDocument()
    })
}

// A composing IME may ignore inputmode changes until the next focus cycle.
// Hide its window without blurring the draft: DSH uses focus for its listbox.
@SuppressLint("ClickableViewAccessibility")
private fun DeviceWebView.observeToolTaps(root: String) {
    var gesture = 0
    fun hideAfterDisclosure(tap: Int, attempts: Int) {
        if (!usable || tap != gesture || !hasWindowFocus() || url?.substringBefore('#') != root) return
        val ime = WindowInsetsCompat.Type.ime()
        if (ViewCompat.getRootWindowInsets(this)?.isVisible(ime) != true) return
        // WebView may deliver the click after ACTION_UP. Never move the button before it opens.
        evaluateJavascript("""!!document.querySelector(
            '[data-composer-card] [data-composer-overlay] [role=listbox], [data-dalapp-options][aria-expanded=true]'
        )?.getClientRects().length""") { open ->
            if (!usable || tap != gesture || !hasWindowFocus() || url?.substringBefore('#') != root) return@evaluateJavascript
            if (open == "true") ViewCompat.getWindowInsetsController(this)?.hide(ime)
            else if (attempts > 1) postOnAnimation { hideAfterDisclosure(tap, attempts - 1) }
        }
    }
    val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { gesture++; return true }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val ime = WindowInsetsCompat.Type.ime()
            if (url?.substringBefore('#') != root || width == 0 ||
                ViewCompat.getRootWindowInsets(this@observeToolTaps)?.isVisible(ime) != true) return false
            val tap = gesture
            val hit = """(() => {
              const scale = visualViewport.width / $width;
              const el = document.elementFromPoint(${e.x} * scale, ${e.y} * scale);
              // Only the two disclosures, which Dalapp clicks at touch-up. Send and
              // other buttons get WebView's delayed click; resizing first moves them away.
              return !!el?.closest('[data-composer-card] button[aria-haspopup=listbox], [data-dalapp-options]');
            })()"""
            evaluateJavascript(hit) { selected ->
                if (selected == "true") hideAfterDisclosure(tap, attempts = 12)
            }
            return false
        }
    })
    setOnTouchListener { _, event -> detector.onTouchEvent(event); false }
}
