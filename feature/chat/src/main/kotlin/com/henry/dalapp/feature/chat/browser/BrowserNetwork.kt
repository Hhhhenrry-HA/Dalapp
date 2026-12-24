package com.henry.dalapp.feature.chat.browser

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.network.DnsLookupScope
import com.henry.dalapp.network.NetworkRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.net.InetAddress
import java.net.ProxySelector
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class BrowserNetwork(private val access: BrowserAccess, context: Context? = null) {
    val local = access.mode == BrowserMode.OFFLINE
    private val connectivity = context?.getSystemService(ConnectivityManager::class.java)
    private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
    private val addresses = BrowserAddressPolicy(access.privateNetwork, Dns.SYSTEM, ::deviceAddresses)
    private val anonymousAddresses = BrowserAddressPolicy(false, Dns.SYSTEM, ::deviceAddresses)
    private val closed = AtomicBoolean(false)
    private val initial = AtomicReference<InitialDocument?>()
    // A server cannot forge the local diagnostic marker in native WebView responses.
    private val failureToken = java.util.UUID.randomUUID().toString()

    fun localFailure(headers: Map<String, String>?): BrowserNetworkException? {
        val value = headers?.entries?.firstOrNull { it.key.equals(LOCAL_FAILURE_HEADER, ignoreCase = true) }?.value
        val prefix = "$failureToken:"
        if (value == null || !value.startsWith(prefix)) return null
        val problem = BrowserNetworkProblem.entries.firstOrNull {
            it.name == value.removePrefix(prefix) && it != BrowserNetworkProblem.HTTP
        }
        return problem?.let { BrowserNetworkException(it) }
    }

    private fun failedResource(failure: BrowserNetworkException): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", failure.problem.localStatus, "Local browser failure",
            mapOf(LOCAL_FAILURE_HEADER to "$failureToken:${failure.problem.name}"), ByteArrayInputStream(ByteArray(0)))
    private val gateway = NetworkRoute.overrideFor(browserDohEndpoint.host)
    private val http = lazy { trackedClient(NetworkRoute.httpBuilder()).build() }
    private val dohHttp = lazy {
        val pinned = checkNotNull(gateway)
        trackedClient(NetworkRoute.httpBuilder().proxy(Proxy(Proxy.Type.HTTP, pinned)))
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = if (hostname == pinned.hostString) {
                    listOf(pinned.address ?: throw UnknownHostException())
                } else throw UnknownHostException()
            })
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }
    private val dnsScope = DnsLookupScope()
    private fun proxyDns(allowLocal: Boolean = false) = browserProxyDns(checkNotNull(gateway), dnsScope, allowLocal) {
        NetworkRoute.withStartupBudget(dohHttp.value, gateway)
    }
    private val proxyPublicAddresses = lazy { BrowserAddressPolicy(false, proxyDns(), ::deviceAddresses) }
    private val proxyNativeAddresses = lazy {
        // Private-network access is never a remembered grant; native pages receive it only after approval.
        val allowLocal = access.mode.native && access.privateNetwork
        BrowserAddressPolicy(allowLocal, proxyDns(allowLocal), ::deviceAddresses)
    }
    private val pinnedHttp = lazy {
        trackedClient(OkHttpClient.Builder())
            .proxy(Proxy.NO_PROXY)
            .dns(proxyPublicAddresses.value)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .build()
    }

    private fun trackedClient(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
            .eventListener(object : okhttp3.EventListener() {
                override fun callStart(call: Call) {
                    active.add(call)
                    // A call that races a close cannot open a socket (regardless of the cleanup sweep).
                    if (!isCurrent()) call.cancel()
                }
                override fun callEnd(call: Call) = release(call)
                override fun callFailed(call: Call, ioe: IOException) = release(call)

                private fun release(call: Call) {
                    active.remove(call)
                    if (closed.get()) browserNetworkCleanup(::evictConnections)
                }
            })
            .addNetworkInterceptor { chain ->
                ensureOpen()
                chain.proceed(chain.request())
            }
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(CALL_SECONDS, TimeUnit.SECONDS)

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        dnsScope.close()
        initial.set(null)
        browserNetworkCleanup {
            active.forEach { it.cancel() }
            evictConnections()
        }
    }

    private fun evictConnections() {
        if (http.isInitialized()) http.value.connectionPool.evictAll()
        if (pinnedHttp.isInitialized()) pinnedHttp.value.connectionPool.evictAll()
        if (dohHttp.isInitialized()) dohHttp.value.connectionPool.evictAll()
    }

    private fun isCurrent(): Boolean = !closed.get() && (local ||
        NetworkRoute.webReady.value && gateway == NetworkRoute.overrideFor(browserDohEndpoint.host))

    private fun ensureOpen() {
        if (!isCurrent()) throw BrowserNetworkException(BrowserNetworkProblem.CLOSED)
    }

    private var currentVpn: Pair<Network, VpnRoute>? = null
    private data class VpnRoute(val policy: BrowserAddressPolicy, val dns: Dns, val socketFactory: javax.net.SocketFactory)

    private fun activeVpn(): Network? = connectivity?.let { manager ->
        manager.activeNetwork?.takeIf {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    @Synchronized private fun routeFor(network: Network): VpnRoute {
        currentVpn?.takeIf { it.first == network }?.let { return it.second }
        val policy = BrowserAddressPolicy(false, object : Dns {
            override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
        }, ::deviceAddresses)
        val dns = object : Dns {
            override fun lookup(hostname: String) = policy.lookup(hostname,
                allowSynthetic = publicDomain(HttpUrl.Builder().scheme("https").host(hostname).build()))
        }
        return VpnRoute(policy, dns, network.socketFactory).also { currentVpn = network to it }
    }

    private fun newCall(request: Request): Call {
        ensureOpen()
        if (gateway != null) {
            // OkHttp may skip Dns for literal IPs. Check those before any CONNECT is possible.
            val origin = request.url.host.takeUnless(::isBrowserIpLiteral)
            if (origin == null) proxyPublicAddresses.value.lookup(request.url.host)
            val client = pinnedHttp.value.newBuilder().socketFactory(BrowserTunnelSockets(gateway, origin)).build()
            return NetworkRoute.withStartupBudget(client, gateway, request.url.host).newCall(request)
        }
        val proxy = browserSystemProxy(request.url)
        val direct = proxy.type() == Proxy.Type.DIRECT
        val vpn = if (direct) activeVpn()?.let(::routeFor) else null
        if (!direct || isBrowserIpLiteral(request.url.host)) {
            checkDestination(request.url, vpn?.policy ?: anonymousAddresses, allowSynthetic = !direct, proxyResolves = !direct)
        }
        // Pin the selected HTTP proxy outright and the VPN case to the same network for DNS
        // and sockets. A VPN disconnect must not turn a synthetic-address request into direct I/O.
        return http.value.newBuilder().proxy(proxy)
            .dns(if (!direct) Dns.SYSTEM else vpn?.dns ?: anonymousAddresses)
            .apply { vpn?.let { socketFactory(it.socketFactory) } }
            .build().newCall(request)
    }

    /** Safe on the main thread: parse the URL without resolving or making a request. */
    fun checkUrl(url: String) {
        val parsed = browserHttpUrl(url)
        if (local) require(url in ASSETS) { "Not a built-in browser asset" }
        else require(parsed.host.trimEnd('.') != ASSET_HOST) { "Reserved browser asset domain" }
    }

    /** IO thread only. This is a preflight, not a pin for a subsequent native WebView request. */
    fun checkRemote(url: String) = networkErrors {
        ensureOpen()
        checkUrl(url)
        val target = browserHttpUrl(url)
        if (gateway != null) {
            proxyNativeAddresses.value.lookup(target.host)
        } else {
            val proxied = browserSystemProxy(target, httpOnly = false).type() != Proxy.Type.DIRECT
            checkDestination(target, addresses, allowSynthetic = proxied || activeVpn() != null, proxyResolves = proxied)
        }
        ensureOpen()
        Unit
    }

    /** Fetch the anonymous main document exactly once; Chromium is only navigated to its final URL. */
    suspend fun prepareInitial(url: String, userAgent: String): String {
        val document = fetchFollowingRedirects(url, userAgent) { response ->
            if (!response.isSuccessful) throw BrowserNetworkException(BrowserNetworkProblem.HTTP, response.code)
            if (response.code == 206) throw BrowserNetworkException(BrowserNetworkProblem.PARTIAL_RESPONSE)
            val body = response.body
            if (body.contentLength() > MAX_INITIAL_DOCUMENT_BYTES) throw BrowserNetworkException(BrowserNetworkProblem.SIZE_LIMIT)
            val mime = body.contentType()
            InitialDocument(response.request.url, mime?.let { "${it.type}/${it.subtype}" } ?: FALLBACK_MIME,
                mime?.charset()?.name(), response.code, responseHeaders(response, access.mode == BrowserMode.PUBLIC),
                readBrowserDownload(body.byteStream(), limit = MAX_INITIAL_DOCUMENT_BYTES, allowEmpty = true))
        }
        ensureOpen()
        initial.set(document)
        if (closed.get()) {
            initial.compareAndSet(document, null)
            ensureOpen()
        }
        return document.url.toString()
    }

    /** WebView worker thread only. A null response opts into Chromium's native network stack. */
    fun intercept(view: WebView, request: WebResourceRequest): WebResourceResponse? = try {
        ensureOpen()
        val url = request.url.toString()
        checkUrl(url)
        when {
            local -> {
                if (request.method != "GET") throw BrowserNetworkException(BrowserNetworkProblem.POLICY)
                WebResourceResponse("application/javascript", "UTF-8", view.context.assets.open(ASSETS.getValue(url)))
            }
            access.mode.native && access.allowsMainFrame(url) -> {
                checkRemote(url)
                ensureOpen()
                null
            }
            access.mode.native && request.isForMainFrame -> throw BrowserNetworkException(BrowserNetworkProblem.POLICY)
            else -> {
                // The final URL also determines Chromium's base URL; never serve these bytes to a different URL.
                val prepared = initial.get()?.takeIf {
                    request.isForMainFrame && request.method == "GET" && sameBrowserDocument(it.url, browserHttpUrl(url))
                }
                if (prepared != null && initial.compareAndSet(prepared, null)) prepared.resource()
                else fetchPublic(url, request)
            }
        }
    } catch (failure: IOException) {
        failedResource(failure.browserNetworkFailure())
    } catch (_: IllegalArgumentException) {
        failedResource(BrowserNetworkException(BrowserNetworkProblem.POLICY))
    } catch (_: SecurityException) {
        failedResource(BrowserNetworkException(BrowserNetworkProblem.POLICY))
    }

    private fun fetchPublic(url: String, request: WebResourceRequest): WebResourceResponse {
        if (request.method != "GET" && request.method != "HEAD") throw BrowserNetworkException(BrowserNetworkProblem.POLICY)
        val outbound = Request.Builder().url(browserHttpUrl(url)).method(request.method, null)
        // Do not replay origin, referrer, cookies, authorization or other browser-controlled headers.
        request.requestHeaders.forEach { (name, value) ->
            if (name.equals("Accept", ignoreCase = true) || name.equals("User-Agent", ignoreCase = true)) {
                outbound.header(name, value)
            }
        }
        val response = newCall(outbound.build()).execute()
        try {
            val status = response.code
            // Subresources/reloads handled directly by Chromium cannot safely substitute a different URL.
            if (status !in 200..599 || status in 300..399) throw BrowserNetworkException(BrowserNetworkProblem.REDIRECT)
            val body = response.body
            if (body.contentLength() > MessageAttachment.MAX_BYTES) throw BrowserNetworkException(BrowserNetworkProblem.SIZE_LIMIT)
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

    suspend fun download(url: String): Triple<String, String, ByteArray> = fetchFollowingRedirects(url, read = ::readDownload)

    // A routed call can include DNS and gateway startup. All hops still share one browser deadline.
    private suspend fun <T : Any> fetchFollowingRedirects(
        url: String, userAgent: String? = null, read: (Response) -> T,
    ): T = withTimeoutOrNull(if (gateway == null) DOWNLOAD_TIMEOUT_MS else BROWSER_DEADLINE) {
        var target = networkErrors { browserHttpUrl(url) }
        for (hop in 0..MAX_REDIRECTS) {
            val call = withContext(Dispatchers.IO) {
                networkErrors {
                    checkUrl(target.toString())
                    newCall(Request.Builder().url(target).apply { userAgent?.let { header("User-Agent", it) } }.build())
                }
            }
            val result = suspendCancellableCoroutine<FetchStep<T>> { waiting ->
                waiting.invokeOnCancellation { browserNetworkCleanup { call.cancel() } }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        waiting.resumeWithException(e.browserNetworkFailure())
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val step = try {
                            response.use {
                                if (it.code in REDIRECT_CODES) {
                                    FetchStep.Redirect(it.header("Location") ?: throw BrowserNetworkException(BrowserNetworkProblem.REDIRECT))
                                } else {
                                    FetchStep.Complete(read(it))
                                }
                            }
                        } catch (failure: Exception) {
                            waiting.resumeWithException(if (failure is IOException) failure.browserNetworkFailure() else failure)
                            return
                        }
                        waiting.resume(step)
                    }
                })
            }
            when (result) {
                is FetchStep.Complete -> return@withTimeoutOrNull result.value
                is FetchStep.Redirect -> {
                    if (hop == MAX_REDIRECTS) throw BrowserNetworkException(BrowserNetworkProblem.REDIRECT)
                    target = browserRedirectDestination(target, result.location)
                }
            }
        }
        throw BrowserNetworkException(BrowserNetworkProblem.REDIRECT)
    } ?: throw BrowserNetworkException(BrowserNetworkProblem.TIMEOUT)

    private fun readDownload(response: Response): Triple<String, String, ByteArray> {
        if (!response.isSuccessful) throw BrowserNetworkException(BrowserNetworkProblem.HTTP, response.code)
        if (response.code == 206) throw BrowserNetworkException(BrowserNetworkProblem.PARTIAL_RESPONSE)
        val body = response.body
        if (body.contentLength() > MessageAttachment.MAX_BYTES) throw BrowserNetworkException(BrowserNetworkProblem.SIZE_LIMIT)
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
    val result = from.resolve(location) ?: throw IOException("Invalid download redirect")
    if (result.username.isNotEmpty() || result.password.isNotEmpty()) throw IOException("Invalid download redirect")
    return result
}

internal fun readBrowserDownload(input: InputStream, limit: Long = MessageAttachment.MAX_BYTES, allowEmpty: Boolean = false): ByteArray {
    val output = ByteArrayOutputStream()
    val chunk = ByteArray(8 * 1024)
    while (true) {
        // Read at most one byte past the remaining quota to distinguish exact limit from overflow.
        val count = input.read(chunk, 0, minOf(chunk.size.toLong(), limit - output.size() + 1).toInt())
        if (count == -1) break
        if (count > limit - output.size()) throw BrowserNetworkException(BrowserNetworkProblem.SIZE_LIMIT)
        output.write(chunk, 0, count)
    }
    if (!allowEmpty && output.size() == 0) throw BrowserNetworkException(BrowserNetworkProblem.EMPTY_RESPONSE)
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
        if (bytes > MessageAttachment.MAX_BYTES) throw BrowserNetworkException(BrowserNetworkProblem.SIZE_LIMIT)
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

private sealed interface FetchStep<out T> {
    data class Redirect(val location: String) : FetchStep<Nothing>
    data class Complete<T>(val value: T) : FetchStep<T>
}

private data class InitialDocument(
    val url: HttpUrl,
    val mime: String,
    val encoding: String?,
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun resource() = WebResourceResponse(mime, encoding, status, "Response", headers, ByteArrayInputStream(body))
}

internal fun sameBrowserDocument(first: HttpUrl, second: HttpUrl) =
    first.newBuilder().fragment(null).build() == second.newBuilder().fragment(null).build()

internal fun browserRedirectDestination(from: HttpUrl, location: String): HttpUrl {
    val target = try { resolveDownloadRedirect(from, location) }
    catch (failure: IOException) { throw BrowserNetworkException(BrowserNetworkProblem.REDIRECT, cause = failure) }
    catch (failure: IllegalArgumentException) { throw BrowserNetworkException(BrowserNetworkProblem.REDIRECT, cause = failure) }
    if (from.isHttps && !target.isHttps) throw BrowserNetworkException(BrowserNetworkProblem.REDIRECT)
    // HTTP redirects inherit the original fragment when Location omits one.
    return if (target.fragment == null && from.fragment != null) target.newBuilder().fragment(from.fragment).build() else target
}

internal fun browserSystemProxy(url: HttpUrl, selector: ProxySelector? = com.henry.dalapp.network.NetworkRoute, httpOnly: Boolean = true): Proxy {
    val proxy = try { selector?.select(url.toUri())?.firstOrNull() ?: Proxy.NO_PROXY }
    catch (_: IllegalArgumentException) { throw BrowserNetworkException(BrowserNetworkProblem.UNSUPPORTED_PROXY) }
    if (httpOnly && proxy.type() == Proxy.Type.SOCKS) throw BrowserNetworkException(BrowserNetworkProblem.UNSUPPORTED_PROXY)
    return proxy
}

internal fun publicDomain(url: HttpUrl): Boolean {
    val host = url.host.trimEnd('.')
    return !isBrowserIpLiteral(host) && host.substringAfterLast('.') !in NONPUBLIC_SUFFIXES &&
        url.topPrivateDomain() != null
}

private fun checkDestination(url: HttpUrl, policy: BrowserAddressPolicy, allowSynthetic: Boolean, proxyResolves: Boolean) {
    policy.checkHost(url.host)
    try { policy.lookup(url.host, allowSynthetic && publicDomain(url)) }
    catch (failure: UnknownHostException) {
        // An OS-selected proxy is trusted for DNS only on normal registrable names. Never turn a
        // local policy rejection into permission to let the proxy try another address.
        if (failure is BrowserDnsPolicyException || !proxyResolves || !publicDomain(url)) throw failure
    }
}

private inline fun <T> networkErrors(block: () -> T): T = try { block() }
catch (failure: IOException) { throw failure.browserNetworkFailure() }
catch (failure: IllegalArgumentException) { throw BrowserNetworkException(BrowserNetworkProblem.POLICY, cause = failure) }
catch (failure: SecurityException) { throw BrowserNetworkException(BrowserNetworkProblem.POLICY, cause = failure) }

private fun browserNetworkCleanup(action: () -> Unit) {
    Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable {
        try { action() } catch (failure: RuntimeException) {
            Log.w("DalappBrowser", "Network cleanup failed (${failure.javaClass.simpleName})")
        }
    })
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

private const val LOCAL_FAILURE_HEADER = "X-Dalapp-Browser-Failure"

private val NONPUBLIC_SUFFIXES = setOf("arpa", "example", "home", "internal", "invalid", "lan", "local", "localhost", "onion", "test")

private val ASSET_HOST = requireNotNull(java.net.URI(CHART_BASE_URL).host)
private val ASSETS = listOf(MERMAID_SCRIPT_URL, ECHARTS_SCRIPT_URL).associateWith {
    java.net.URI(it).path.removePrefix("/assets/")
}
private const val FALLBACK_MIME = "application/octet-stream"
private const val PUBLIC_CSP = "default-src 'none'; worker-src 'none'; object-src 'none'; frame-src 'none'; " +
    "base-uri 'none'; form-action 'none'; style-src 'unsafe-inline' http: https:; " +
    "img-src http: https: data:; font-src http: https: data:"
// Anonymous main document bytes are held until Chromium requests the final URL. Keep the
// allocation bounded per live page independently of the much larger attachment download quota.
private const val MAX_INITIAL_DOCUMENT_BYTES = 2L * 1024 * 1024
private const val CALL_SECONDS = 20L
private const val DOWNLOAD_TIMEOUT_MS = 30_000L
private const val MAX_REDIRECTS = 5
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
