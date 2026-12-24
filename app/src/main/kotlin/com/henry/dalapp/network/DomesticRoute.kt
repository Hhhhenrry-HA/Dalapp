package com.henry.dalapp.network

import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** A decision is made before sending even one byte upstream. Null means selected outbound only. */
internal class DomesticRoute(
    private val rules: Lazy<ChinaRules?>,
    private val domestic: Dns,
    private val local: Dns = Dns.SYSTEM,
) {
    private val lanDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val host = hostname.removeSuffix(".")
            if (!host.endsWith(".local", ignoreCase = true)) throw UnknownHostException()
            return local.lookup(host).also { result ->
                if (result.isEmpty() || result.any { !it.lan() }) throw UnknownHostException()
            }
        }
    }

    fun browserDns(host: String): Dns? = when {
        host.removeSuffix(".").endsWith(".local", ignoreCase = true) -> lanDns.takeIf { rules.value != null }
        directDomain(host) -> domestic
        else -> null
    }

    private fun directDomain(host: String) = !host.removeSuffix(".").equals(testHost, ignoreCase = true) &&
        rules.value?.matchesDomain(host) == true

    /** Budget classification only: null uses the node, true includes the dedicated HTTPS DNS lookup. */
    fun needsDomesticDns(target: String): Boolean? {
        val loaded = rules.value ?: return null
        val host = target.removeSurrounding("[", "]").removeSuffix(".")
        val literal = try { literalAddress(host) } catch (_: IllegalArgumentException) { return null }
        if (literal != null) return false.takeIf { loaded.routesDirectly(literal) }
        if (host.endsWith(".local", ignoreCase = true)) return false
        return true.takeIf { directDomain(host) }
    }

    private fun ChinaRules.routesDirectly(address: InetAddress) =
        address.lan() || address.isPublicDnsAddress() && matchesAddress(address)

    fun addresses(host: String, pinnedOrigin: String? = null): List<InetAddress>? {
        val loaded = rules.value ?: return null
        val address = literalAddress(host)
        // Anonymous browser CONNECT carries only a vetted address. Preserve its original domain's
        // decision even for an overseas CDN edge; never do a second DNS lookup on this path.
        if (pinnedOrigin != null) {
            if (address == null || !address.isPublicDnsAddress()) throw IOException()
            return if (directDomain(pinnedOrigin)) listOf(address) else null
        }
        if (address != null) {
            if (loaded.routesDirectly(address)) return listOf(address)
            return null
        }
        if (host.removeSuffix(".").endsWith(".local", ignoreCase = true)) return lanDns.lookup(host)
        if (!directDomain(host)) return null
        return domestic.lookup(host).also { result ->
            if (result.isEmpty() || result.any { !it.isPublicDnsAddress() }) throw UnknownHostException()
        }
    }

    private companion object {
        val testHost = NETWORK_TEST_URL.toHttpUrl().host
    }
}

/** Only explicit RFC 1918 / ULA addresses, not link-local, metadata, CGNAT or VPN fake IPs. */
private fun InetAddress.lan(): Boolean {
    val bytes = address
    return if (bytes.size == 4) isSiteLocalAddress else (bytes[0].toInt() and 0xfe) == 0xfc &&
        !bytes.contentEquals(ec2Metadata) && !bytes.contentEquals(googleMetadata)
}

private val ec2Metadata = InetAddress.getByName("fd00:ec2::254").address
private val googleMetadata = InetAddress.getByName("fd20:ce::254").address

/** Never pass an unverified hostname to the platform resolver. */
internal fun literalAddress(host: String): InetAddress? {
    if (host.length !in 2..45) return null
    if (':' in host) {
        if (host.any { it !in "0123456789abcdefABCDEF:." }) return null
        val canonical = HttpUrl.Builder().scheme("https").host(host).build().host
        return if (':' in canonical) InetAddress.getByName(canonical) else literalAddress(canonical)
    }
    if (!host.all { it in '0'..'9' || it == '.' }) return null
    val parts = host.split('.')
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for (index in parts.indices) {
        val octet = parts[index].toIntOrNull() ?: return null
        if (octet !in 0..255 || parts[index] != octet.toString()) return null
        bytes[index] = octet.toByte()
    }
    return InetAddress.getByAddress(bytes)
}

internal data class GatewayTarget(val host: String, val port: Int, val originLine: String?) {
    val tunnel get() = originLine == null

    companion object {
        /** A nonstandard request can never grant a direct route. Preserve raw path/query octets. */
        fun parse(line: ByteArray): GatewayTarget? {
            val request = line.toString(Charsets.ISO_8859_1).removeSuffix("\r\n")
            val (method, target, version) = request.split(' ', limit = 3)
            val tunnel = method == "CONNECT"
            val uri = try { URI(if (tunnel) "http://$target" else target) } catch (_: java.net.URISyntaxException) { return null }
            val host = uri.host?.removeSurrounding("[", "]")?.removeSuffix(".")?.lowercase() ?: return null
            if (uri.rawUserInfo != null || uri.rawFragment != null || '%' in host || host.isEmpty() ||
                !uri.scheme.equals("http", ignoreCase = true) || uri.rawAuthority.orEmpty().endsWith(':')) return null
            if (tunnel && (uri.port == -1 || !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null)) return null
            val port = if (uri.port == -1) 80 else uri.port
            if (port !in 1..65535) return null
            val origin = if (tunnel) null else {
                val path = uri.rawPath.orEmpty().ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
                "$method $path $version\r\n"
            }
            return GatewayTarget(host, port, origin)
        }
    }
}
