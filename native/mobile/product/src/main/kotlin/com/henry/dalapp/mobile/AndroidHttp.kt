package com.henry.dalapp.mobile

import android.content.Context
import com.henry.dalapp.contract.resident.WireProxyServer
import com.henry.dalapp.contract.resident.WireTransportRoute
import com.henry.dalapp.contract.resident.WireWebMetadata
import com.henry.dalapp.contract.resident.WireWebSystem
import com.henry.dalapp.network.AndroidProxy
import com.henry.dalapp.network.WebSockets
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

/** Apply the exact route selected by Rust to one cancellable system call. */
internal class AndroidHttp(
    base: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build(),
    private val context: Context? = null,
) : HttpChannel {
    // JNI entry point. Rust selects the pinned destination and channel type.
    fun ssh(): AndroidSsh = JschChannel(context)
    fun catalog(): ByteArray = AndroidLinuxPackages.catalog(checkNotNull(context).assets)
    fun linuxAsset(arch: String) = AndroidLinuxPackages.upload(checkNotNull(context).assets, arch)

    private val client = base.newBuilder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    // Read Android's selected transport and DNS facts for this exact hop. Rust
    // decides whether this destination may use them.
    override fun webSystem(url: ByteArray): ByteArray {
        val request = url.decodeToString().toHttpUrl()
        val selected = java.net.ProxySelector.getDefault()?.select(request.toUri())?.firstOrNull() ?: Proxy.NO_PROXY
        val manager = context?.getSystemService(android.net.ConnectivityManager::class.java)
        val network = manager?.activeNetwork
        val vpn = network != null && manager?.getNetworkCapabilities(network)
            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        val addresses = try {
            network?.getAllByName(request.host) ?: InetAddress.getAllByName(request.host)
        } catch (_: UnknownHostException) {
            emptyArray<InetAddress>()
        }
        val endpoint = selected.address() as? InetSocketAddress
        return WireWebSystem(
            selected.type().name, endpoint?.hostString, endpoint?.port, network?.networkHandle,
            vpn, request.topPrivateDomain() != null,
            addresses.map { checkNotNull(it.hostAddress).substringBefore('%') },
        ).wire().toString().encodeToByteArray()
    }

    override fun deviceAddresses() =
        com.henry.dalapp.network.deviceAddresses().toString().encodeToByteArray()

    override fun supports(url: ByteArray) = url.decodeToString().toHttpUrlOrNull() != null

    override fun prepare(method: ByteArray, url: ByteArray, headers: ByteArray, body: ByteArray,
                         proxy: ByteArray?): HttpChannel.Request {
        val destination = url.decodeToString().toHttpUrl()
        val builder = Request.Builder().url(destination)
        for (pair in headers.json().jsonArray) {
            val values = pair.jsonArray
            builder.addHeader(values[0].jsonPrimitive.content, values[1].jsonPrimitive.content)
        }
        val request = when (method.decodeToString()) {
            "GET" -> builder.get()
            "HEAD" -> builder.head()
            "POST" -> builder.post(object : RequestBody() {
                override fun contentType() = null // Rust supplied Content-Type.
                override fun contentLength() = body.size.toLong()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sink.write(body) }
            })
            else -> throw HttpChannel.NotSentException("method")
        }.build()
        val dispatch = Dispatch()
        val routed = client.newBuilder().eventListener(dispatch)
        val route = proxy?.let { routed.applyRoute(it.decodeToString()) }
        return Exchange(routed, request, dispatch, route, context)
    }

    private fun OkHttpClient.Builder.applyRoute(value: String): WireTransportRoute.Core? {
        if (value.startsWith("{")) return applyRoute(WireTransportRoute.read(Json.parseToJsonElement(value)))
        // Explicit, Rust-validated service endpoint in HttpChannel's host:port format.
        val endpoint = ("http://" + value).toHttpUrl()
        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(endpoint.host, endpoint.port)))
        return null
    }

    private fun OkHttpClient.Builder.applyRoute(route: WireTransportRoute): WireTransportRoute.Core? {
        fun bindNetwork(expected: Long?, systemProxy: Boolean) {
            val active = context?.getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork
            if (active?.networkHandle != expected) throw HttpChannel.NotSentException("network")
            active?.let { socketFactory(it.socketFactory) }
            if (systemProxy && active != null) {
                dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String) = active.getAllByName(hostname).toList()
                })
            }
        }
        fun deadline(ms: Long?) {
            if (ms == null) return
            callTimeout(ms, TimeUnit.MILLISECONDS)
            connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
        }
        fun direct(host: String?, pins: List<String>?, ms: Long?) {
            deadline(ms)
            proxy(Proxy.NO_PROXY)
            if (pins == null) return
            val resolved = pins.map { InetAddress.getByName(it) }
            dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (hostname != host || resolved.isEmpty()) throw UnknownHostException()
                    return resolved
                }
            })
            if (ms != null) retryOnConnectionFailure(true)
        }
        fun via(server: WireProxyServer, type: Proxy.Type, ms: Long?) {
            deadline(ms)
            proxy(Proxy(type, InetSocketAddress.createUnresolved(server.server, server.port)))
            if (type == Proxy.Type.HTTP && (server.username != null || server.password != null)) {
                val basic = okhttp3.Credentials.basic(server.username.orEmpty(), server.password.orEmpty())
                proxyAuthenticator(credentials(basic))
            }
        }
        when (route) {
            is WireTransportRoute.Direct -> direct(route.host, route.addresses, route.timeout_ms)
            is WireTransportRoute.SystemDirect -> {
                bindNetwork(route.network, false)
                direct(route.host, route.addresses, route.timeout_ms)
            }
            is WireTransportRoute.SystemHttp -> {
                bindNetwork(route.network, true)
                via(route.config, Proxy.Type.HTTP, route.timeout_ms)
            }
            is WireTransportRoute.Http -> via(route.config, Proxy.Type.HTTP, route.timeout_ms)
            is WireTransportRoute.Socks -> via(route.config, Proxy.Type.SOCKS, route.timeout_ms)
            is WireTransportRoute.Core -> {
                if (route.addresses == null) deadline(route.timeout_ms)
                else direct(route.host, route.addresses, route.timeout_ms)
                return route
            }
        }
        return null
    }

    override fun open(method: ByteArray, url: ByteArray, headers: ByteArray, body: ByteArray,
                      proxy: ByteArray?): HttpChannel.Stream {
        val pending = prepare(method, url, headers, body, proxy)
        try {
            if (!pending.ready() || !pending.connect()) throw HttpChannel.NotSentException("connect")
            return pending
        } catch (e: Exception) {
            pending.close()
            throw e
        }
    }

    // Keep the selected node alive until the last APK byte has been read.
    internal suspend fun <T> releaseClient(
        route: WireTransportRoute?, action: suspend (OkHttpClient) -> T
    ): T {
        val builder = client.newBuilder().followRedirects(true)
        val core = route?.let { builder.applyRoute(it) }
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        val lease = core?.let { AndroidProxy.acquire(checkNotNull(context), it) { job?.isActive == false } }
        return try {
            if (lease != null) builder.proxy(Proxy(Proxy.Type.HTTP, lease.address))
                .proxyAuthenticator(credentials(okhttp3.Credentials.basic("app", lease.password)))
            action(builder.build())
        } finally { lease?.close() }
    }

    private class Dispatch : EventListener() {
        val started = AtomicBoolean()
        override fun requestHeadersStart(call: Call) { started.set(true) }
    }

    private class Exchange(
        private val builder: OkHttpClient.Builder,
        private val request: Request,
        private val dispatch: Dispatch,
        private val route: WireTransportRoute.Core?,
        private val context: Context?,
    ) : HttpChannel.Request {
        private val cancelled = AtomicBoolean()
        @Volatile private var call: Call? = null
        private var lease: AndroidProxy.Lease? = null
        private var response: Response? = null
        override fun ready(): Boolean {
            try {
                if (route != null) {
                    val instance = AndroidProxy.acquire(context ?: return false, route, cancelled::get)
                    lease = instance
                    if (route.addresses != null) {
                        builder.socketFactory(WebSockets(instance)).protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                    } else {
                        builder.proxy(Proxy(Proxy.Type.HTTP, instance.address))
                            .proxyAuthenticator(credentials(okhttp3.Credentials.basic("app", instance.password)))
                    }
                }
                call = builder.build().newCall(request)
                return !cancelled.get()
            } catch (_: IOException) {
                return false
            }
        }
        override fun connect() = connect(false)
        override fun connectWeb() = connect(true)
        private fun connect(web: Boolean): Boolean {
            try {
                val pending = checkNotNull(call)
                if (cancelled.get()) return false
                response = pending.execute()
                return true
            } catch (failure: IOException) {
                if (web || dispatch.started.get()) throw failure
                return false
            }
        }

        override fun status() = checkNotNull(response).code
        override fun mcpSession() = checkNotNull(response).header("Mcp-Session-Id")?.encodeToByteArray()
        override fun webMetadata() = checkNotNull(response).let { response ->
            val media = response.body.contentType()
            val mime = media?.let { "${it.type}/${it.subtype}" }
            val disposition = response.header("Content-Disposition")
            WireWebMetadata(
                mime, media?.charset()?.name(), response.header("Location"), disposition,
                android.webkit.URLUtil.guessFileName(
                    response.request.url.newBuilder().query(null).fragment(null).build().toString(),
                    disposition, mime,
                ),
                response.headers("Content-Security-Policy"),
            ).wire().toString().encodeToByteArray()
        }
        override fun read(maxBytes: Int): ByteArray? {
            val source = checkNotNull(response).body.source()
            if (!source.request(1)) return null
            return source.readByteArray(minOf(maxBytes.toLong(), source.buffer.size))
        }
        override fun cancel() {
            cancelled.set(true)
            call?.cancel()
        }
        override fun close() {
            try { response?.close() } finally { lease?.close(); lease = null }
        }
    }
}

private fun credentials(basic: String) = okhttp3.Authenticator { _, response ->
    if (response.request.header("Proxy-Authorization") != null) null
    else response.request.newBuilder().header("Proxy-Authorization", basic).build()
}
