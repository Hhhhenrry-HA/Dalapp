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
    @Volatile private var endpoint: InetSocketAddress? = null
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

    fun install(address: InetSocketAddress?) {
        val retired = synchronized(sessions) {
            if (endpoint == address) return
            endpoint = address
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
        expectedGateway: InetSocketAddress, connectGateway: (InetSocketAddress, Int) -> Unit,
    ) {
        val originalTimeout = socket.soTimeout
        try {
            if (endpoint != expectedGateway || host.isLoopbackAddress || port !in 1..65535) throw IOException()
            val timeout = if (timeoutMillis > 0) timeoutMillis else 15_000
            connectGateway(expectedGateway, timeout)
            if (socket.remoteSocketAddress != expectedGateway || endpoint != expectedGateway) throw IOException()
            socket.soTimeout = timeout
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
        }
    }

    fun httpBuilder(): OkHttpClient.Builder {
        val pool = ConnectionPool()
        synchronized(pools) { pools[pool] = Unit }
        return OkHttpClient.Builder().connectionPool(pool).proxySelector(this)
            .addNetworkInterceptor { chain ->
                // An HTTP/2 stream can borrow a still-active connection from before a switch.
                val required = overrideFor(chain.request().url.host)
                if (required != null && chain.connection()?.route()?.proxy?.address() != required) {
                    throw IOException("Network route changed")
                }
                chain.proceed(chain.request())
            }
    }
}
