package com.henry.dalapp.feature.chat.browser

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.ValueCallback
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.URI

internal class BrowserUploads {
    internal class Request(val page: BrowserPage, val url: String, val origin: String, val callback: ValueCallback<Array<Uri>>) {
        val token = Any()
        val revision = page.rendered.revision
        var selected by mutableStateOf<Uri?>(null)
    }

    var request by mutableStateOf<Request?>(null)
        private set
    private var picking: Any? = null

    fun begin(page: BrowserPage, callback: ValueCallback<Array<Uri>>): Boolean {
        val url = page.view.url ?: return false
        val origin = url.siteOrigin() ?: return false
        if (request != null || picking != null) return false
        request = Request(page, url, origin, callback)
        return true
    }

    fun startPicker(request: Request, launch: () -> Unit) {
        if (this.request !== request || picking != null || request.selected != null) return
        if (!valid(request)) return complete(request, null)
        picking = request.token
        try {
            launch()
        } catch (_: android.content.ActivityNotFoundException) {
            picking = null
            complete(request, null)
        }
    }

    fun selected(context: Context, uri: Uri?) {
        val token = picking ?: return
        picking = null
        val active = request?.takeIf { it.token === token } ?: return
        if (uri != null && valid(active) && isExternalDocument(context, uri)) active.selected = uri
        else complete(active, null)
    }

    fun approve(request: Request) = complete(request, request.selected.takeIf { valid(request) })

    fun cancel(page: BrowserPage? = null) {
        request?.takeIf { page == null || it.page === page }?.let { complete(it, null) }
    }

    private fun valid(request: Request) = BrowserHost.isManual(request.page.view) &&
        request.page.rendered.revision == request.revision && request.page.view.url == request.url

    private fun complete(request: Request, uri: Uri?) {
        if (this.request !== request) return
        this.request = null
        request.callback.onReceiveValue(uri?.let { arrayOf(it) })
    }

    private fun isExternalDocument(context: Context, uri: Uri): Boolean {
        val authority = uri.authority ?: return false
        if (uri.scheme != "content" || !DocumentsContract.isDocumentUri(context, uri)) return false
        val provider = context.packageManager.resolveContentProvider(authority, 0) ?: return false
        return provider.packageName != context.packageName
    }
}

internal fun String.siteOrigin(): String? {
    val uri = try { URI(this) } catch (_: java.net.URISyntaxException) { return null }
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase() ?: return null
    if (scheme != "https" && scheme != "http") return null
    val port = uri.port.takeUnless { it == -1 || (scheme == "https" && it == 443) || (scheme == "http" && it == 80) }
    return "$scheme://$host" + (port?.let { ":$it" } ?: "")
}
