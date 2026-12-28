package com.henry.dalapp.mobile

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/** Single-use, display-only renderer. Neither consumer can load arbitrary source
 * into a view, inherit the other consumer's view, or attach a script bridge. */
internal class StaticPage private constructor(private val document: String) {
    companion object {
        suspend fun prepare(source: String): StaticPage? = withContext(Dispatchers.Default) {
            try { StaticHtml.document(source)?.let(::StaticPage) } catch (_: IllegalArgumentException) { null }
        }
    }

    private var web: WebView? = null
    private var closed = false
    var failed by mutableStateOf(false)
        private set
    var committed by mutableStateOf(false)
        private set

    fun visible(): Boolean {
        val view = web ?: return false
        return committed && view.isAttachedToWindow && view.hasWindowFocus() && view.isShown &&
            view.windowVisibility == View.VISIBLE && view.getGlobalVisibleRect(Rect())
    }

    fun close() {
        closed = true
        val view = web ?: return
        web = null
        // AndroidView owns the frame. Do not wait for a new Compose frame on pause.
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
    }

    private fun unavailable() {
        close()
        failed = true
    }

    private fun display(frame: FrameLayout) {
        if (closed) return
        try {
            val view = WebView(frame.context)
            web = view
            view.isSaveEnabled = false
            view.isSaveFromParentEnabled = false
            view.importantForAutofill = WebView.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            view.setOnLongClickListener { true }
            view.settings.apply {
                javaScriptEnabled = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                domStorageEnabled = false
                setGeolocationEnabled(false)
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                loadsImagesAutomatically = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                    WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                override fun onPageCommitVisible(view: WebView, url: String?) {
                    if (web === view) committed = true
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (web === view && request.isForMainFrame) unavailable()
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (web === view) unavailable()
                    return true
                }
            }
            frame.addView(view)
            view.loadDataWithBaseURL(null, document, "text/html", "utf-8", null)
        } catch (_: RuntimeException) { unavailable() }
    }

    @Composable fun ColumnScope.Content() {
        AndroidView(modifier = Modifier.fillMaxWidth().weight(1f),
            factory = { context -> FrameLayout(context).also(::display) }, onRelease = { close() })
    }
}
