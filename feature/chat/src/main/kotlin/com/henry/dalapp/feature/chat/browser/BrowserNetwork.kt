package com.henry.dalapp.feature.chat.browser

import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.henry.dalapp.agent.MessageAttachment
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class BrowserNetwork(private val access: BrowserAccess) {
    val local = access.mode == BrowserMode.OFFLINE
    private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
    private val addresses = BrowserAddressPolicy(access.privateNetwork, Dns.SYSTEM, ::deviceAddresses)
    private val http = lazy {
        OkHttpClient.Builder()
            .eventListener(object : okhttp3.EventListener() {
                override fun callStart(call: Call) {
                    active.add(call)
                    if (closed) call.cancel()
                }
                override fun callEnd(call: Call) { active.remove(call) }
                override fun callFailed(call: Call, ioe: IOException) { active.remove(call) }
            })
            .addInterceptor { chain ->
                val target = chain.request().url.host
                if (':' in target || target.all { it.isDigit() || it == '.' }) addresses.lookup(target)
                chain.proceed(chain.request())
            }
            .dns(addresses)
            .proxy(Proxy.NO_PROXY)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(CALL_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val client by http
    @Volatile private var closed = false

    fun close() {
        closed = true
        active.forEach { it.cancel() }
        active.clear()
        if (http.isInitialized()) {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
        }
    }

    /** Safe on the main thread: parse the URL without resolving or making a request. */
    fun checkUrl(url: String) {
        val parsed = browserHttpUrl(url)
        if (local) require(url in ASSETS) { "Not a built-in browser asset" }
        else require(parsed.host.trimEnd('.') != ASSET_HOST) { "Reserved browser asset domain" }
    }

    /** IO thread only. This is a preflight, not a pin for a subsequent native WebView request. */
    fun checkRemote(url: String) {
        require(!local) { "Network is unavailable for local rendering" }
        checkUrl(url)
        addresses.lookup(browserHttpUrl(url).host)
    }

    /** WebView worker thread only. A null response opts into Chromium's native network stack. */
    fun intercept(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        if (closed) return denied()
        val url = request.url.toString()
        return try {
            checkUrl(url)
            if (local) {
                if (request.method != "GET") return denied()
                WebResourceResponse("application/javascript", "UTF-8", view.context.assets.open(ASSETS.getValue(url)))
            } else if (access.mode.native) {
                if (!access.allowsMainFrame(url)) {
                    // A trusted page may use external assets, but not other sites' shared credentials.
                    return if (request.isForMainFrame) denied() else fetchPublic(url, request)
                }
                // WebView does not expose native DNS binding or every redirect here.
                checkRemote(url)
                if (closed) denied() else null
            } else {
                fetchPublic(url, request)
            }
        } catch (_: IllegalArgumentException) {
            denied()
        } catch (_: IOException) {
            denied()
        } catch (_: SecurityException) {
            denied()
        }
    }

    private fun fetchPublic(url: String, request: WebResourceRequest): WebResourceResponse {
        if (request.method != "GET" && request.method != "HEAD") return denied()
        val outbound = Request.Builder().url(browserHttpUrl(url)).method(request.method, null)
        // Do not replay origin, referrer, cookies, authorization or other browser-controlled headers.
        request.requestHeaders.forEach { (name, value) ->
            if (name.equals("Accept", ignoreCase = true) || name.equals("User-Agent", ignoreCase = true)) {
                outbound.header(name, value)
            }
        }
        val response = client.newCall(outbound.build()).execute()
        try {
            val status = response.code
            // WebResourceResponse disallows 3xx. Following behind Chromium's back would assign
            // the final document to the wrong URL/origin (including the base URL for subresources).
            if (status !in 200..599 || status in 300..399) {
                response.close()
                return denied()
            }
            val body = response.body
            if (body.contentLength() > MessageAttachment.MAX_BYTES) {
                response.close()
                return denied()
            }
            val contentType = body.contentType()
            val mime = contentType?.let { "${it.type}/${it.subtype}" } ?: FALLBACK_MIME
            val headers = responseHeaders(response, access.mode == BrowserMode.PUBLIC)
            return WebResourceResponse(mime, contentType?.charset()?.name(), status,
                response.message.takeIf { text -> text.isNotBlank() && text.all { it in ' '..'~' } } ?: "Response",
                headers, LimitedResponseStream(body.byteStream(), response))
        } catch (failure: Exception) {
            response.close()
            throw failure
        }
    }

    suspend fun download(url: String): Triple<String, String, ByteArray> = withTimeout(DOWNLOAD_TIMEOUT_MS) {
        require(!local) { "Network is unavailable for local rendering" }
        var target = browserHttpUrl(url)
        repeat(MAX_REDIRECTS + 1) { hop ->
            checkUrl(target.toString())
            val result = suspendCancellableCoroutine<DownloadStep> { waiting ->
                val call = client.newCall(Request.Builder().url(target).build())
                waiting.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        waiting.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val step = try {
                            response.use {
                                if (it.code in REDIRECT_CODES) {
                                    DownloadStep.Redirect(it.header("Location") ?: throw IOException("Missing download redirect"))
                                } else {
                                    DownloadStep.Complete(readDownload(it))
                                }
                            }
                        } catch (failure: Exception) {
                            waiting.resumeWithException(failure)
                            return
                        }
                        waiting.resume(step)
                    }
                })
            }
            when (result) {
                is DownloadStep.Complete -> return@withTimeout result.value
                is DownloadStep.Redirect -> {
                    if (hop == MAX_REDIRECTS) throw IOException("Too many download redirects")
                    val destination = resolveDownloadRedirect(target, result.location)
                    if (target.isHttps && !destination.isHttps) throw IOException("Insecure download redirect")
                    target = destination
                }
            }
        }
        error("Download redirect budget exhausted")
    }

    private fun readDownload(response: Response): Triple<String, String, ByteArray> {
        if (!response.isSuccessful || response.code == 206) throw IOException("Download failed (${response.code})")
        val body = response.body
        if (body.contentLength() > MessageAttachment.MAX_BYTES) throw IOException("Download exceeds attachment size limit")
        val mime = body.contentType()?.let { "${it.type}/${it.subtype}" } ?: FALLBACK_MIME
        val filename = URLUtil.guessFileName(response.request.url.toString(), response.header("Content-Disposition"), mime)
            .substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
            .trim().take(150).takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "download"
        return Triple(filename, mime, readBrowserDownload(body.byteStream()))
    }
}

internal fun resolveDownloadRedirect(from: okhttp3.HttpUrl, location: String): okhttp3.HttpUrl {
    val raw = try {
        java.net.URI(location)
    } catch (failure: java.net.URISyntaxException) {
        throw IOException("Invalid download redirect", failure)
    }
    if ('\\' in location || raw.rawAuthority?.any { it == '@' || it == '%' } == true) {
        throw IOException("Invalid download redirect")
    }
    if (raw.isAbsolute) return browserHttpUrl(location)
    // OkHttp resolves query-only references and dot segments against the URL actually fetched.
    return from.resolve(location) ?: throw IOException("Invalid download redirect")
}

internal fun readBrowserDownload(input: InputStream, limit: Long = MessageAttachment.MAX_BYTES): ByteArray {
    val output = ByteArrayOutputStream()
    val chunk = ByteArray(8 * 1024)
    while (true) {
        // Read at most one byte past the remaining quota to distinguish exact limit from overflow.
        val count = input.read(chunk, 0, minOf(chunk.size.toLong(), limit - output.size() + 1).toInt())
        if (count == -1) break
        if (count > limit - output.size()) throw IOException("Download exceeds attachment size limit")
        output.write(chunk, 0, count)
    }
    if (output.size() == 0) throw IOException("Empty download")
    return output.toByteArray()
}

private class LimitedResponseStream(input: InputStream, private val response: Response) : FilterInputStream(input) {
    private var bytes = 0L
    private var ended = false
    override fun read(): Int = consume { super.read().also { if (it >= 0) bytes++ } }
    override fun read(output: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        return consume {
            super.read(output, offset, minOf(length.toLong(), MessageAttachment.MAX_BYTES - bytes + 1).toInt())
                .also { if (it > 0) bytes += it }
        }
    }

    override fun skip(count: Long): Long {
        if (count <= 0 || ended) return 0
        return try {
            super.skip(minOf(count, MessageAttachment.MAX_BYTES - bytes + 1)).also {
                bytes += it
                checkLimit()
            }
        } catch (failure: IOException) {
            close()
            throw failure
        }
    }

    private fun checkLimit() {
        if (bytes > MessageAttachment.MAX_BYTES) throw IOException("Browser resource exceeds size limit")
    }

    private inline fun consume(read: () -> Int): Int {
        if (ended) return -1
        try {
            val result = read()
            checkLimit()
            if (result == -1) close()
            return result
        } catch (failure: IOException) {
            close()
            throw failure
        }
    }

    override fun close() {
        if (!ended) {
            ended = true
            response.close()
        }
    }
}

private sealed interface DownloadStep {
    data class Redirect(val location: String) : DownloadStep
    data class Complete(val value: Triple<String, String, ByteArray>) : DownloadStep
}

private fun responseHeaders(response: Response, scripts: Boolean): Map<String, String> = buildMap {
    // Keep this a small allowlist. Set-Cookie, authentication challenges, reporting endpoints,
    // Refresh, Link/preconnect, and cross-origin grants must not gain native browser semantics.
    val policies = response.headers.values("Content-Security-Policy").flatMap { it.split(',') }.map { policy ->
        policy.split(';').map(String::trim).filterNot { directive ->
            directive.takeWhile { !it.isWhitespace() }.lowercase() in setOf("report-uri", "report-to")
        }.joinToString("; ")
    }.filter(String::isNotBlank)
    val scriptPolicy = if (scripts) "sandbox allow-scripts; script-src 'unsafe-inline' https:; connect-src https:" else
        "script-src 'none'; connect-src 'none'"
    put("Content-Security-Policy", (policies + "$PUBLIC_CSP; $scriptPolicy").joinToString(", "))
    response.header("Content-Disposition")?.let { put("Content-Disposition", it) }
    put("X-Content-Type-Options", "nosniff")
    put("Cache-Control", "no-store")
    put("Referrer-Policy", "no-referrer")
}

private fun denied() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

private val ASSET_HOST = requireNotNull(java.net.URI(CHART_BASE_URL).host)
private val ASSETS = listOf(MERMAID_SCRIPT_URL, ECHARTS_SCRIPT_URL).associateWith {
    java.net.URI(it).path.removePrefix("/assets/")
}
private const val FALLBACK_MIME = "application/octet-stream"
private const val PUBLIC_CSP = "default-src 'none'; worker-src 'none'; object-src 'none'; frame-src 'none'; " +
    "base-uri 'none'; form-action 'none'; style-src 'unsafe-inline' http: https:; " +
    "img-src http: https: data:; font-src http: https: data:"
private const val CALL_SECONDS = 20L
private const val DOWNLOAD_TIMEOUT_MS = 30_000L
private const val MAX_REDIRECTS = 5
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
