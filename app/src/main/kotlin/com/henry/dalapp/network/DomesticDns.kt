package com.henry.dalapp.network

import java.io.Closeable
import java.io.IOException
import java.net.IDN
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.net.SocketFactory

private const val DNS_QUERY_TIMEOUT_MS = 4_000
internal const val DOMESTIC_DNS_BUDGET_MS = 2 * DNS_QUERY_TIMEOUT_MS

/** Blocking, dedicated resolver for already-classified domestic hostnames. Owns its transport. */
internal class DomesticDns(interceptor: Interceptor? = null, socketFactory: SocketFactory? = null) : CancellableDns, Closeable {
    private val transport = lazy { newClient(interceptor, socketFactory) }

    private val lock = Any()
    private val lookups = Semaphore(16)
    private val calls = mutableSetOf<Call>()
    private var closed = false

    override fun lookup(hostname: String, scope: DnsLookupScope?): List<InetAddress> {
        scope?.ensureOpen()
        if (!lookups.tryAcquire()) throw UnknownHostException()
        try {
            val host = dnsName(hostname)
            val addresses = (query(host, A, scope) + query(host, AAAA, scope)).distinct()
            scope?.ensureOpen()
            synchronized(lock) {
                if (closed || addresses.isEmpty()) throw UnknownHostException()
                return addresses
            }
        } catch (_: IOException) {
            // Transport exceptions can contain the URL and thus the target hostname.
            throw UnknownHostException()
        } catch (_: IllegalArgumentException) {
            throw UnknownHostException()
        } finally {
            lookups.release()
        }
    }

    private fun query(host: String, type: Int, scope: DnsLookupScope?): List<InetAddress> {
        val url = endpoint.newBuilder().addQueryParameter("name", host).addQueryParameter("type", type.toString()).build()
        val call = synchronized(lock) {
            if (closed) throw UnknownHostException()
            transport.value.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).also { calls.add(it) }
        }
        fun resolve() = call.execute().use { response ->
            if (response.code != 200) throw UnknownHostException()
            val body = response.body
            val media = body.contentType()
            if (media?.type != "application" || media.subtype != "json") throw UnknownHostException()
            val source = body.source()
            if (source.request(MAX_REPLY_BYTES + 1)) throw UnknownHostException()
            answers(host, type, source.readByteArray().decodeToString(throwOnInvalidSequence = true))
        }
        try {
            return scope?.execute(call, ::resolve) ?: resolve()
        } finally {
            synchronized(lock) { calls.remove(call) }
        }
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            calls.toList()
        }
        active.forEach(Call::cancel)
        if (transport.isInitialized()) transport.value.connectionPool.evictAll()
    }

    private companion object {
        const val A = 1
        const val AAAA = 28
        const val CNAME = 5
        const val MAX_REPLY_BYTES = 32_768L
        // AliDNS JSON API; /dns-query is the separate RFC 8484 wire-format endpoint.
        val endpoint = "https://dns.alidns.com/resolve".toHttpUrl()
        val bootstrap = listOf(
            InetAddress.getByAddress(byteArrayOf(223.toByte(), 5, 5, 5)),
            InetAddress.getByAddress(byteArrayOf(0x24, 0, 0x32, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)),
        )
        val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

        fun newClient(interceptor: Interceptor?, socketFactory: SocketFactory?): OkHttpClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String) =
                    if (hostname == endpoint.host) bootstrap else throw UnknownHostException()
            })
            // Race TCP routes within one deadline; both use dns.alidns.com for SNI and certificate verification.
            .fastFallback(true).retryOnConnectionFailure(true)
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(DNS_QUERY_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
            .apply {
                if (interceptor != null) addInterceptor(interceptor)
                if (socketFactory != null) socketFactory(socketFactory)
            }
            .build()

        fun dnsName(input: String): String {
            require(input.length in 1..254)
            val host = IDN.toASCII(input, IDN.USE_STD3_ASCII_RULES).removeSuffix(".").lowercase()
            val labels = host.split('.')
            require(host.length <= 253 && labels.size >= 2 && labels.all(label::matches) && labels.last().any { it in 'a'..'z' })
            require(labels.last() !in setOf("local", "localhost", "internal", "onion"))
            return host
        }

        fun JsonObject.string(key: String): String = (get(key) as? JsonPrimitive)
            ?.takeIf { it.isString }?.content ?: throw IllegalArgumentException()

        fun JsonObject.number(key: String): Int = (get(key) as? JsonPrimitive)
            ?.takeUnless { it.isString }?.intOrNull ?: throw IllegalArgumentException()

        fun answers(host: String, type: Int, body: String): List<InetAddress> {
            val reply = Json.parseToJsonElement(body) as? JsonObject ?: throw IllegalArgumentException()
            require(reply.number("Status") == 0 && reply["TC"] == JsonPrimitive(false))
            val question = reply["Question"] as? JsonObject ?: throw IllegalArgumentException()
            require(question.number("type") == type && dnsName(question.string("name")) == host)
            val section = reply["Answer"] ?: return emptyList() // NOERROR / NODATA may omit Answer.
            require(section is JsonArray && section.size <= 128)
            val aliases = mutableMapOf<String, String>()
            val records = mutableMapOf<String, MutableList<InetAddress>>()
            for (entry in section) {
                val rr = entry as? JsonObject ?: throw IllegalArgumentException()
                val owner = dnsName(rr.string("name"))
                val data = rr.string("data")
                when (rr.number("type")) {
                    CNAME -> {
                        val target = dnsName(data)
                        val previous = aliases.put(owner, target)
                        require(previous == null || previous == target)
                    }
                    type -> {
                        val address = requireNotNull(literalAddress(data))
                        require(address.address.size == (if (type == A) 4 else 16) && (':' in data) == (type == AAAA))
                        require(address.isPublicDnsAddress())
                        records.getOrPut(owner) { mutableListOf() }.add(address)
                    }
                    else -> throw IllegalArgumentException()
                }
            }
            val visited = mutableSetOf<String>()
            var owner = host
            while (true) {
                require(visited.add(owner))
                val next = aliases[owner] ?: break
                require(owner !in records)
                owner = next
            }
            require(visited.containsAll(aliases.keys) && records.keys.all { it == owner })
            return records[owner].orEmpty()
        }

    }
}

/** Conservative global-unicast policy, including the special-use ranges blocked by the browser. */
internal fun InetAddress.isPublicDnsAddress(): Boolean {
    val octets = address
    fun octet(index: Int) = octets[index].toInt() and 255
    if (octets.size !in setOf(4, 16) || isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress ||
        isSiteLocalAddress || isMulticastAddress) return false
    val (a, b, c, d) = (0..3).map(::octet)
    if (octets.size == 16) {
        return a in 0x20..0x3f && !(a == 0x20 && (b == 2 || b == 1 && (c < 2 || c == 0x0d && d == 0xb8))) &&
            !(a == 0x3f && b == 0xff && c < 0x10)
    }
    return !(a == 0 || a >= 224 || a == 100 && b in 64..127 ||
        a == 168 && b == 63 && c == 129 && d == 16 ||
        a == 192 && (b == 0 && c in setOf(0, 2) || b == 88 && c == 99) ||
        a == 198 && (b in 18..19 || b == 51 && c == 100) || a == 203 && b == 0 && c == 113)
}
