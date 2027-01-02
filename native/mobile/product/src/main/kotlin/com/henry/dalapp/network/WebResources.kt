package com.henry.dalapp.network

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.contract.resident.WireBrowserCommand as Browser
import com.henry.dalapp.contract.resident.WireWebResourceHeader
import com.henry.dalapp.mobile.bindingCode
import com.henry.dalapp.R
import java.io.ByteArrayInputStream
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl

internal fun deviceAddresses() = buildJsonArray {
    val networks = NetworkInterface.getNetworkInterfaces() ?: return@buildJsonArray
    while (networks.hasMoreElements()) {
        val list = networks.nextElement().inetAddresses
        while (list.hasMoreElements()) {
            val address = list.nextElement()
            val literal = address.hostAddress?.substringBefore('%') ?: continue
            add(okhttp3.HttpUrl.Builder().scheme("https").host(literal).build().host)
        }
    }
}

internal class WebIssue(
    val kind: String, val http: Int? = null,
) : Exception() {
    val responseStatus get() = http?.takeIf { it in 400..599 } ?: when (kind) {
        "denied" -> 403
        "web_timeout" -> 504
        "budget" -> 413
        else -> 502
    }

    fun message(context: Context): String {
        if (http != null) return context.getString(R.string.web_http_status, http)
        return context.getString(when (kind) {
            "profile" -> R.string.web_unsupported
            "renderer" -> R.string.web_renderer_gone
            "web_dns" -> R.string.web_dns_failed
            "web_tls" -> R.string.web_tls_failed
            "web_timeout" -> R.string.web_timed_out
            "web_redirect" -> R.string.web_redirect_failed
            "web_socks" -> R.string.web_socks_unsupported
            "denied" -> R.string.web_address_denied
            "budget" -> R.string.web_size_failed
            "unavailable" -> R.string.web_connection_failed
            else -> R.string.web_task_failed
        })
    }
}

internal fun Exception.webIssue(): WebIssue {
    if (this is WebIssue) return this
    if (this is kotlinx.coroutines.TimeoutCancellationException) return WebIssue("web_timeout")
    val kind = bindingCode() ?: return WebIssue("failed")
    return if (kind.startsWith("web_http:")) WebIssue("http", kind.substringAfter(':').toIntOrNull())
        else WebIssue(kind)
}

/** Chromium receives only the response for this exact request or an explicit
 * native browsing decision. A rejected request never falls through to the OS. */
internal class WebResources(
    private val context: Context,
    private val resident: AndroidResident,
    private val window: Long,
    private val page: String,
    private val chart: String?,
    private val offline: Boolean,
) {
    private val failure = AtomicReference<WebIssue?>(null)
    fun httpFailure(status: Int) = failure.getAndSet(null) ?: WebIssue("http", status)
    private val initial = AtomicReference<Frame?>(null)
    @Volatile private var closed = false
    @Volatile var manual = false
    private val events = ArrayDeque<String>()

    @Synchronized fun event(value: String) {
        if (manual || closed) return
        if (events.size == 60) events.removeFirst()
        events.addLast(value.take(256))
    }

    @Synchronized fun diagnostics() = buildJsonObject {
        put("kind", "diagnostics")
        putJsonArray("items") { events.forEach { add(it) } }
    }

    fun close() {
        closed = true
        initial.set(null)
    }

    private class Frame(val data: ByteArray) {
        private val buffer = ByteBuffer.wrap(data)
        val fields: WireWebResourceHeader
        init {
            check(buffer.remaining() >= Int.SIZE_BYTES)
            val length = buffer.int
            check(length in 1..buffer.remaining())
            fields = WireWebResourceHeader.read(Json.parseToJsonElement(
                ByteArray(length).also { buffer.get(it) }.decodeToString()
            ))
        }
        val native get() = fields is WireWebResourceHeader.Native
        val responseFields get() = fields as WireWebResourceHeader.Response
        fun response() = responseFields.let { header ->
            WebResourceResponse(
                header.mime, header.encoding, header.status, "Response", header.headers,
                ByteArrayInputStream(data, buffer.position(), buffer.remaining()),
            )
        }
    }

    private fun fetch(url: String, method: String, main: Boolean, first: Boolean, agent: String?): Frame {
        check(!closed)
        val target = url.toHttpUrl()
        event(method + " " + target.newBuilder().username("").password("")
            .encodedPath("/").query(null).fragment(null).build())
        val frame = Frame(resident.webResource(Browser.Resource(
            window.toULong(), page, url, method, main, first, agent?.takeIf { it.isNotEmpty() }
        )))
        check(!closed)
        return frame
    }

    // WebView's navigation and file chooser callbacks require an immediate
    // answer. This operation checks only the live page, never the network.
    fun allowsMainFrame(address: String): Boolean {
        if (offline || closed) return false
        return try {
            val reply = resident.webResource(Browser.Navigation(window.toULong(), page, address))
            Json.parseToJsonElement(reply.decodeToString()).jsonPrimitive.boolean
        } catch (e: Exception) {
            failure.set(e.webIssue())
            false
        }
    }

    fun prepare(url: String, agent: String): WireWebResourceHeader {
        val frame = fetch(url, "GET", true, true, agent)
        if (!frame.native) initial.set(frame)
        return frame.fields
    }

    fun response(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        val method = request.method
        try {
            check(!closed)
            if (offline) {
                check(chart == url && method == "GET")
                return WebResourceResponse("application/javascript", "UTF-8",
                    context.assets.open("dalapp-browser/" + checkNotNull(request.url.lastPathSegment)))
            }
            val prepared = if (request.isForMainFrame && method == "GET") initial.getAndSet(null) else null
            if (prepared != null) {
                check(prepared.responseFields.url.toHttpUrl().newBuilder().fragment(null).build() ==
                    url.toHttpUrl().newBuilder().fragment(null).build())
                return prepared.response()
            }
            val frame = fetch(url, method, request.isForMainFrame, false, request.requestHeaders["User-Agent"])
            return if (frame.native) null else frame.response()
        } catch (e: Exception) {
            val issue = e.webIssue()
            if (request.isForMainFrame) failure.set(issue)
            event(issue.http?.let { "HTTP $it" } ?: issue.kind)
            return WebResourceResponse("text/plain", "UTF-8", issue.responseStatus, "Unavailable", emptyMap(), null)
        }
    }
}
