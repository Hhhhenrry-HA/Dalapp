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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun DevicePage(store: WebDeviceStore, device: WebDevice, launch: WebLaunch, visible: Boolean, switch: () -> Unit, backToLocal: () -> Unit, login: () -> Unit) {
    var failure by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var menu by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    var browser by remember { mutableStateOf<WebView?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    var release by remember { mutableStateOf<String?>(null) }
    var readyPage by remember { mutableIntStateOf(0) }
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
    LaunchedEffect(manager, readyPage, visible) {
        if (visible && failure == 0 && manager?.busy == false) manager.onVisible(readyPage)
    }
    if (visible && failure == 0 && manager?.shown == true) AddonPanel(device, manager) { browser?.reload() }
    fun leaveComposer() {
        browser?.evaluateJavascript("document.activeElement?.closest('[data-composer-input]')?.blur()", null)
        keyboard?.hide()
    }
    fun retry() {
        generation++
        failure = 0
        loading = true
    }
    BackHandler(enabled = visible && !menu) {
        // System Back stays within the active device. Device changes are explicit menu actions.
        if (failure == 0 && !loading) browser?.evaluateJavascript(CLOSE_WEB_LAYER, null)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val showDeviceBar = maxHeight >= 230.dp || failure != 0
        Column(Modifier.fillMaxSize()) {
            if (visible && showDeviceBar) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { leaveComposer(); switch() }, modifier = Modifier.weight(1f, fill = false)) {
                        Icon(Icons.Rounded.Devices, contentDescription = stringResource(R.string.web_switch))
                        Spacer(Modifier.width(8.dp))
                        Text(device.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(Icons.Rounded.KeyboardArrowDown, null)
                        if (manager?.needsAttention == true) {
                            Spacer(Modifier.width(6.dp))
                            Icon(Icons.Rounded.Warning, stringResource(R.string.addon_attention_badge),
                                Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                        }
                    }
                    Box {
                        IconButton(onClick = {
                            leaveComposer()
                            menu = true
                        }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.web_more)) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.web_local)) }, onClick = { menu = false; backToLocal() })
                            DropdownMenuItem(text = { Text(stringResource(R.string.addon_title)) }, enabled = manager != null,
                                onClick = { menu = false; manager?.open(optional = false) })
                            DropdownMenuItem(text = { Text(stringResource(R.string.addon_optional)) }, enabled = manager != null,
                                onClick = { menu = false; manager?.open(optional = true) })
                            DropdownMenuItem(text = { Text(stringResource(R.string.web_login)) }, onClick = { menu = false; login() })
                        }
                    }
                }
            }
            if (failure != 0) {
                if (visible) ConnectionProblem(device, failure, ::retry, login, switch)
            } else key(generation) {
                Box(Modifier.fillMaxSize()) {
                    WebDocument(launch, visible, { release = null; browser = it }, { loading = it }, { failure = it }) { version ->
                        release = version
                        if (version != null) readyPage++
                    }
                    if (visible && loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

// DSH views are in-page state, even when a workspace fills the screen. Use
// their own dismiss actions to preserve the current session and its open tabs.
private const val CLOSE_WEB_LAYER = """(() => {
  if (!window.__DSH_BOOT__) return;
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
    return;
  }
  const mask = document.querySelector('[data-sidebar-drawer]:not([data-sidebar-collapsed]) [data-sidebar-mask]');
  if (mask && visible(mask)) { mask.click(); return; }
  if (click('[data-dockkit-float-active] [data-dockkit-float-close]')) return;
  if (click('[data-dockkit-float] [data-dockkit-float-close]')) return;
  if (click('[data-session-panel-toggle][aria-expanded="true"]')) return;
  if (click('button[data-dalapp-options][aria-expanded="true"]')) return;
  click('[data-sidebar-right-open] [data-sidebar-right-toggle]');
})()"""

@Composable
private fun ConnectionProblem(device: WebDevice, status: Int, retry: () -> Unit, login: () -> Unit, leave: () -> Unit) {
    val detail = when (status) {
        401 -> stringResource(R.string.web_auth)
        403 -> stringResource(R.string.web_denied)
        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> stringResource(R.string.web_tls)
        WebViewClient.ERROR_REDIRECT_LOOP -> stringResource(R.string.web_redirect)
        in 400..599 -> stringResource(R.string.web_http, status)
        else -> stringResource(R.string.web_network)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(Icons.Rounded.CloudOff, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(18.dp))
        Text(stringResource(R.string.web_failed, device.name), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(detail, Modifier.padding(vertical = 12.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val auth = status == 401 || status == 403
        Button(onClick = if (auth) login else retry) { Text(stringResource(if (auth) R.string.web_login else R.string.web_retry)) }
        TextButton(onClick = leave) { Text(stringResource(R.string.web_switch)) }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebDocument(launch: WebLaunch, visible: Boolean, attach: (WebView?) -> Unit, loading: (Boolean) -> Unit, fail: (Int) -> Unit, ready: (String?) -> Unit) {
    val chooser = rememberDocumentChooser()
    val scope = rememberCoroutineScope()
    val style = rememberWebStyle()
    val currentStyle by rememberUpdatedState(style)
    var document by remember { mutableStateOf<WebView?>(null) }
    LaunchedEffect(document, style) { document?.applyWebStyle(launch.root, style) }
    AndroidView(modifier = Modifier.fillMaxSize().clipToBounds(), factory = { context ->
        val root = launch.root.toHttpUrl()
        WebView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
            }
            observeToolTaps(launch.root)
            webChromeClient = chooser
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url.toString().toHttpUrlOrNull()
                    val blocked = url == null || url.scheme != root.scheme || url.host != root.host || url.port != root.port ||
                        url.username.isNotEmpty() || url.password.isNotEmpty()
                    if (blocked && request.isRedirect && request.isForMainFrame) fail(ERROR_REDIRECT_LOOP)
                    return blocked
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) fail(error.errorCode)
                }
                // DSH serves its interactive pairing page at the unauthenticated root with HTTP 401.
                private var checkPairing = false

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (!request.isForMainFrame) return
                    if (response.statusCode == 401 && request.url.toString() == launch.root) checkPairing = true
                    else fail(response.statusCode)
                }
                override fun onPageFinished(view: WebView, url: String) {
                    loading(false)
                    view.clearHistory()
                    if (url.substringBefore('#') != launch.root) return
                    if (checkPairing) {
                        checkPairing = false
                        view.evaluateJavascript("!!document.querySelector('dsh-device-pairing')") { pairedPage ->
                            if (pairedPage != "true" && view.url == url && view.webViewClient === this) fail(401)
                        }
                    } else {
                        view.evaluateJavascript("window.__DSH_BOOT__?.release?.version || null") { result ->
                            if (view.url == url && view.webViewClient === this && result.startsWith('"')) {
                                ready(result.trim('"').takeIf { it.length in 1..64 })
                            }
                        }
                        if (document === view) view.applyWebStyle(launch.root, currentStyle)
                        else document = view
                        // Persist the host's cookie before an immediate process stop after sign-in.
                        scope.launch(Dispatchers.IO) { CookieManager.getInstance().flush() }
                    }
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    fail(ERROR_UNKNOWN)
                    return true
                }
            }
            attach(this)
            loadUrl(launch.takeUrl())
        }
    }, update = { view ->
        view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        if (!visible) view.clearFocus()
    }, onRelease = { view ->
        document = null
        attach(null)
        view.stopLoading()
        view.webViewClient = WebViewClient()
        view.destroy()
    })
}

// A composing IME may ignore inputmode changes until the next focus cycle.
// Hide its window without blurring the draft: DSH uses focus for its listbox.
@SuppressLint("ClickableViewAccessibility")
private fun WebView.observeToolTaps(root: String) {
    var gesture = 0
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
                if (selected == "true" && tap == gesture && hasWindowFocus() && url?.substringBefore('#') == root) {
                    ViewCompat.getWindowInsetsController(this@observeToolTaps)?.hide(ime)
                }
            }
            return false
        }
    })
    setOnTouchListener { _, event -> detector.onTouchEvent(event); false }
}
