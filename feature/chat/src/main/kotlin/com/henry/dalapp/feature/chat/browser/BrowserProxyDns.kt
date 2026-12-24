package com.henry.dalapp.feature.chat.browser

import com.henry.dalapp.network.CancellableDns
import com.henry.dalapp.network.DnsLookupScope
import com.henry.dalapp.network.NetworkRoute
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import javax.net.SocketFactory

/** Use a resolver reached through the chosen outbound; 1.1.1.1 needs no bootstrap DNS. */
internal val browserDohEndpoint: HttpUrl = "https://1.1.1.1/dns-query".toHttpUrl()

internal fun browserProxyDns(
    gateway: InetSocketAddress,
    scope: DnsLookupScope,
    allowLocal: Boolean = false,
    client: () -> OkHttpClient,
): Dns = browserDohDns(
    direct = { NetworkRoute.directDnsFor(gateway, it) },
    scope = scope,
    allowLocal = allowLocal,
) { host, type ->
    val url = browserDohEndpoint.newBuilder().addQueryParameter("name", host).addQueryParameter("type", type.toString()).build()
    val request = Request.Builder().url(url).header("Accept", "application/dns-json").build()
    client().newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw IOException()
        readBrowserDownload(response.body.byteStream(), limit = 64 * 1024L).decodeToString()
    }
}

/** Resolve both families before choosing a route: mixed public/private answers must fail together. */
internal fun browserDohDns(
    direct: (String) -> Dns? = { null },
    scope: DnsLookupScope? = null,
    allowLocal: Boolean = false,
    query: (String, Int) -> String,
): Dns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        scope?.ensureOpen()
        if (isBrowserIpLiteral(hostname)) return listOf(numericBrowserAddress(hostname))
        val url = HttpUrl.Builder().scheme("https").host(hostname).build()
        val local = url.host.removeSuffix(".").endsWith(".local")
        if (!(local && allowLocal) && !publicDomain(url)) throw BrowserDnsPolicyException(BrowserNetworkProblem.POLICY)
        direct(url.host)?.let { resolver ->
            val result = if (resolver is CancellableDns) resolver.lookup(url.host, scope) else resolver.lookup(url.host)
            scope?.ensureOpen()
            return result
        }
        if (local) throw BrowserDnsPolicyException(BrowserNetworkProblem.POLICY)
        try {
            return (dohAnswers(query(hostname, 1), 1) + dohAnswers(query(hostname, 28), 28)).distinct()
                .ifEmpty { throw UnknownHostException() }
        } catch (failure: Exception) {
            throw UnknownHostException().apply { initCause(failure) }
        }
    }
}

private fun dohAnswers(body: String, type: Int): List<InetAddress> {
    val message = Json.parseToJsonElement(body).jsonObject
    require(message["Status"]?.jsonPrimitive?.intOrNull == 0)
    return message["Answer"]?.jsonArray.orEmpty().mapNotNull { answer ->
        val record = answer as JsonObject
        if (record["type"]?.jsonPrimitive?.intOrNull != type) return@mapNotNull null
        val value = requireNotNull(record["data"]?.jsonPrimitive?.contentOrNull)
        require((':' in value) == (type == 28))
        numericBrowserAddress(value)
    }
}

private fun numericBrowserAddress(value: String): InetAddress {
    if (':' in value) {
        // OkHttp validates the entire numeric IPv6 form (including any embedded IPv4 suffix).
        require(value.all { it in "0123456789abcdefABCDEF:." })
        val validated = HttpUrl.Builder().scheme("https").host(value).build().host
        // Only canonical IPv6 or the equivalent canonical IPv4-mapped address reaches this API.
        if (':' in validated) return InetAddress.getByName(validated)
        return numericBrowserAddress(validated)
    }
    val octets = value.split('.')
    if (octets.size != 4 || octets.any { it.isEmpty() || it.any { char -> char !in '0'..'9' } }) throw UnknownHostException()
    return InetAddress.getByAddress(octets.map { octet ->
        val n = octet.toIntOrNull()?.takeIf { it in 0..255 } ?: throw UnknownHostException()
        n.toByte()
    }.toByteArray())
}

/** Socket endpoint is the vetted IP; OkHttp still sees the original HTTPS origin for Host, SNI and TLS identity. */
internal data class BrowserTunnelSockets(private val gateway: InetSocketAddress, private val origin: String?) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val address = endpoint as? InetSocketAddress ?: throw IOException()
            val vetted = address.address ?: throw IOException()
            NetworkRoute.connectPinned(this, vetted, address.port, timeout, gateway, origin, ::connectGateway)
        }

        private fun connectGateway(address: InetSocketAddress, timeout: Int) = super.connect(address, timeout)
    }

    override fun createSocket(host: String, port: Int): Socket = throw IOException()
    override fun createSocket(host: InetAddress, port: Int): Socket = throw IOException()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = throw IOException()
    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = throw IOException()
}
