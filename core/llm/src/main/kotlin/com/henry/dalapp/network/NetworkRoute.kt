package com.henry.dalapp.network

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/** Only the Android application installs an override. Server JVMs keep their own selector. */
object NetworkRoute : ProxySelector() {
    private val pools = WeakHashMap<ConnectionPool, Unit>()
    private val sessions = WeakHashMap<Any, () -> Unit>()

    /** A long-lived SSH/RPC channel can outlive the client that opened it. Register only after
     * the handshake and reject a stale handshake under the same lock as a route switch. */
    fun <T : Any> trackSession(session: T, host: String, expected: InetSocketAddress?, close: (T) -> Unit): Boolean =
        synchronized(sessions) {
            if (overrideFor(host) != expected) return@synchronized false
            if (!loopback(host)) {
                val reference = java.lang.ref.WeakReference(session)
                sessions[session] = { reference.get()?.let(close) }
            }
            true
        }
    private class Gateway(
        val address: InetSocketAddress,
        val directDns: ((String) -> okhttp3.Dns?)?,
        val directSetupMillis: ((String) -> Int?)?,
        val startupMillis: () -> Int,
    ) {
        val origins = java.util.concurrent.ConcurrentHashMap<SocketAddress, String>()
    }

    /** Invoked after browser domain policy checks, on its DNS worker. Never borrow a new route. */
    fun directDnsFor(address: InetSocketAddress, host: String): okhttp3.Dns? {
        val active = installed?.takeIf { it.address == address } ?: throw java.net.UnknownHostException()
        return active.directDns?.invoke(host)
    }

    /** Called after the gateway verifies the other socket belongs to this process. */
    fun pinnedOrigin(address: InetSocketAddress, peer: SocketAddress): String? {
        val active = installed?.takeIf { it.address == address } ?: throw IOException()
        return active.origins[peer]
    }

    @Volatile private var installed: Gateway? = null
    private val endpoint get() = installed?.address
    val webReady = kotlinx.coroutines.flow.MutableStateFlow(true)
    val enabled get() = endpoint != null

    private fun loopback(host: String): Boolean {
        val name = host.removeSurrounding("[", "]").trimEnd('.')
        return name.equals("localhost", true) || name == "::1" || name == "0:0:0:0:0:0:0:1" ||
            (name.startsWith("127.") && name.split('.').let { parts ->
                parts.size == 4 && parts.all { part ->
                    part.length in 1..3 && part.all { it in '0'..'9' } && part.toInt() <= 255
                }
            })
    }

    fun overrideFor(host: String): InetSocketAddress? = endpoint?.takeUnless { loopback(host) }

    private fun gatewayAt(address: InetSocketAddress?) = installed?.takeIf { it.address == address }

    private fun addTimeout(base: Int, extra: Int): Int =
        (base.toLong() + extra).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun setupReadTimeout(base: Int, direct: Int?, cold: Int): Int = when {
        base <= 0 -> base
        direct != null -> maxOf(base, addTimeout(direct, 1_000)) // Allow time to hand back the CONNECT response.
        else -> addTimeout(base, cold)
    }

    /** For the SSH HTTP CONNECT response only; the caller restores its normal SSH timeout. IO thread only. */
    fun gatewayHandshakeTimeout(address: InetSocketAddress, host: String, timeout: Int): Int {
        val owner = gatewayAt(address) ?: return timeout
        val direct = owner.directSetupMillis?.invoke(host)
        return setupReadTimeout(timeout, direct, if (direct == null) owner.startupMillis() else 0)
    }

    /** A request may have to wait for gateway setup before ordinary I/O begins. Recheck per
     * call so the extra allowance is never stored on the shared client. A host requires IO. */
    fun withStartupBudget(client: OkHttpClient, address: InetSocketAddress?, host: String? = null): OkHttpClient {
        val owner = gatewayAt(address) ?: return client
        val direct = host?.let { owner.directSetupMillis?.invoke(it) }
        val cold = if (direct == null) owner.startupMillis() else 0
        val call = client.callTimeoutMillis.let { if (it > 0) addTimeout(it, direct ?: cold) else it }
        val read = setupReadTimeout(client.readTimeoutMillis, direct, cold)
        if (call == client.callTimeoutMillis && read == client.readTimeoutMillis) return client
        return client.newBuilder().callTimeout(call.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(read.toLong(), TimeUnit.MILLISECONDS).build()
    }

    /** For short-lived HTTP requests routed by this selector. Classify the origin on the caller's IO thread. */
    fun newCall(client: OkHttpClient, request: okhttp3.Request): okhttp3.Call {
        val host = request.url.host
        return withStartupBudget(client, overrideFor(host), host).newCall(request)
    }

    fun install(
        address: InetSocketAddress?,
        directDns: ((String) -> okhttp3.Dns?)? = null,
        directSetupMillis: ((String) -> Int?)? = null,
        startupMillis: () -> Int = { 0 },
    ) {
        val retired = synchronized(sessions) {
            if (endpoint == address) return
            installed = address?.let { Gateway(it, directDns, directSetupMillis, startupMillis) }
            sessions.values.toList().also { sessions.clear() }
        }
        for (close in retired) kotlinx.coroutines.Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable(close))
        synchronized(pools) { pools.keys.toList() }.forEach { it.evictAll() }
    }

    override fun select(uri: URI): List<Proxy> {
        // System PAC lookup may block across an enable. Never interpret a change as a loopback exception.
        val active = endpoint ?: run {
            val system = getDefault()?.select(uri) ?: listOf(Proxy.NO_PROXY)
            endpoint ?: return system
        }
        if (loopback(uri.host.orEmpty())) return listOf(Proxy.NO_PROXY)
        return listOf(Proxy(Proxy.Type.HTTP, active))
    }

    override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {
        if (!enabled) getDefault()?.connectFailed(uri, sa, ioe)
    }

    /** CONNECT an already-vetted address without giving the proxy a hostname to re-resolve.
     * Keep the caller's real Socket so TLS still uses its original hostname and file descriptor. */
    fun connectPinned(
        socket: Socket, host: InetAddress, port: Int, timeoutMillis: Int,
        expectedGateway: InetSocketAddress, origin: String?, connectGateway: (InetSocketAddress, Int) -> Unit,
    ) {
        val originalTimeout = socket.soTimeout
        var registered: SocketAddress? = null
        val owner = installed
        try {
            if (owner == null || owner.address != expectedGateway || host.isLoopbackAddress || port !in 1..65535) throw IOException()
            val timeout = if (timeoutMillis > 0) timeoutMillis else 15_000
            connectGateway(expectedGateway, timeout)
            if (socket.remoteSocketAddress != expectedGateway || installed !== owner) throw IOException()
            if (owner.directDns != null && origin != null) {
                val peer = socket.localSocketAddress ?: throw IOException()
                if (owner.origins.putIfAbsent(peer, origin) != null) throw IOException()
                registered = peer
            }
            val direct = owner.directSetupMillis?.invoke(origin ?: host.hostAddress.orEmpty()) != null
            // The browser already resolved the name and pins the IP; its normal CONNECT timeout
            // covers the direct dial. Only the node path can wait for a cold REALITY probe.
            socket.soTimeout = setupReadTimeout(timeout, null, if (direct) 0 else owner.startupMillis())
            val ip = host.hostAddress ?: throw IOException()
            val target = if (':' in ip) "[$ip]:$port" else "$ip:$port"
            val request = "CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            val response = socket.getInputStream()
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) {
                val byte = response.read()
                if (byte < 0 || header.length >= 8192) throw IOException()
                header.append(byte.toChar())
            }
            val status = header.toString().substringBefore("\r\n").split(' ', limit = 3)
            if (status.first() !in setOf("HTTP/1.0", "HTTP/1.1") || status.getOrNull(1) != "200" ||
                endpoint != expectedGateway) throw IOException()
            socket.soTimeout = originalTimeout
        } catch (error: Exception) {
            socket.close()
            throw error
        } finally {
            registered?.let { owner?.origins?.remove(it) }
        }
    }

    fun httpBuilder(): OkHttpClient.Builder {
        val pool = ConnectionPool()
        synchronized(pools) { pools[pool] = Unit }
        return OkHttpClient.Builder().connectionPool(pool).proxySelector(this)
            .addNetworkInterceptor { chain ->
                // An HTTP/2 stream can borrow a still-active connection from before a switch.
                val request = chain.request()
                val required = overrideFor(request.url.host)
                if (required != null && chain.connection()?.route()?.proxy?.address() != required) {
                    throw IOException("Network route changed")
                }
                // The gateway routes only the first plaintext request. Retire this socket even
                // if the origin omits Connection: close. CONNECT and upgrades own their tunnels.
                val singleRequest = required != null && !request.url.isHttps && request.header("Upgrade") == null
                chain.proceed(if (singleRequest) request.newBuilder().header("Connection", "close").build() else request)
            }
    }
}
