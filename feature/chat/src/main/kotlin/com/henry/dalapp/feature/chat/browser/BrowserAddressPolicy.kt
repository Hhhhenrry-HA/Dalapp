package com.henry.dalapp.feature.chat.browser

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI
import java.net.UnknownHostException

/** Checks the addresses the HTTP client will actually connect to, not a parallel DNS probe. */
internal class BrowserAddressPolicy(
    private val allowPrivate: Boolean,
    private val dns: Dns,
    private val localAddresses: () -> Set<InetAddress>,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> = lookup(hostname, allowSynthetic = false)

    fun checkHost(hostname: String) {
        val host = hostname.trimEnd('.').lowercase()
        if (host == "metadata" || host.startsWith("metadata.") || host == "instance-data" ||
            host.startsWith("instance-data.") || (!allowPrivate &&
                (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")))) {
            throw BrowserDnsPolicyException(BrowserNetworkProblem.POLICY)
        }
    }

    fun lookup(hostname: String, allowSynthetic: Boolean): List<InetAddress> {
        checkHost(hostname)
        val addresses = dns.lookup(hostname)
        val local = try {
            if (allowPrivate) emptySet() else localAddresses()
        } catch (failure: SecurityException) {
            throw BrowserDnsPolicyException(BrowserNetworkProblem.POLICY).apply { initCause(failure) }
        }
        if (addresses.isEmpty()) throw UnknownHostException()
        if (addresses.any { forbiddenAlways(it) || it in local ||
                !it.isSyntheticBrowserAddress() && !allowPrivate && !globallyRoutable(it) }) {
            throw BrowserDnsPolicyException(BrowserNetworkProblem.POLICY)
        }
        if (addresses.any { it.isSyntheticBrowserAddress() } && (!allowSynthetic || isBrowserIpLiteral(hostname))) {
            throw BrowserDnsPolicyException(BrowserNetworkProblem.UNVERIFIABLE_ADDRESS)
        }
        return addresses
    }
}

internal fun isBrowserIpLiteral(host: String) = ':' in host || host.trimEnd('.').all { it.isDigit() || it == '.' }

private fun InetAddress.isSyntheticBrowserAddress(): Boolean = address.let {
    it.size == 4 && (it[0].toInt() and 255) == 198 && it[1].toInt() in 18..19
}

internal fun browserHttpUrl(value: String): HttpUrl {
    val uri = runCatching { URI(value) }.getOrNull()
    val authority = uri?.rawAuthority
    require(uri != null && !uri.isOpaque && authority != null && '@' !in authority && '%' !in authority &&
        uri.scheme?.lowercase() in setOf("http", "https") && '\\' !in value) { "Invalid browser URL" }
    return requireNotNull(value.toHttpUrlOrNull()) { "Invalid browser URL" }
}

internal fun deviceAddresses(): Set<InetAddress> = buildSet {
    val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@buildSet
    while (interfaces.hasMoreElements()) {
        val addresses = interfaces.nextElement().inetAddresses
        while (addresses.hasMoreElements()) add(addresses.nextElement())
    }
}

private fun forbiddenAlways(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isMulticastAddress || address.isLinkLocalAddress) return true
    // Android/Java normally canonicalizes IPv4-mapped IPv6 addresses to Inet4Address.
    val bytes = address.address.map { it.toInt() and 255 }
    if (bytes.size == 4) return bytes == listOf(100, 100, 100, 200) || bytes == listOf(168, 63, 129, 16) || bytes[0] >= 224
    if (bytes.size != 16) return true
    return bytes == listOf(0xfd, 0, 0x0e, 0xc2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0x54) || // fd00:ec2::254
        bytes == listOf(0xfd, 0x20, 0, 0xce, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0x54) || // fd20:ce::254
        // Do not permit translation or tunnel prefixes that can carry a second private address.
        bytes.take(12).all { it == 0 } && !address.isLoopbackAddress ||
        bytes.take(10).all { it == 0 } && bytes[10] == 255 && bytes[11] == 255 ||
        bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xff && bytes[3] == 0x9b ||
        bytes[0] == 0x20 && (bytes[1] == 0x02 || bytes[1] == 1 && bytes[2] == 0 && bytes[3] == 0)
}

private fun globallyRoutable(address: InetAddress): Boolean {
    if (address.isLoopbackAddress || address.isSiteLocalAddress) return false
    val bytes = address.address.map { it.toInt() and 255 }
    val (a, b, c) = bytes
    if (bytes.size == 16) {
        return a in 0x20..0x3f &&
            !(a == 0x20 && b == 1 && (c < 2 || c == 0x0d && bytes[3] == 0xb8)) &&
            !(a == 0x3f && b == 0xff && (c and 0xf0) == 0) // 3fff::/20 documentation space
    }
    return !(a == 0 || a == 100 && b in 64..127 ||
        a == 192 && (b == 0 && c in setOf(0, 2) || b == 88 && c == 99) ||
        a == 198 && (b in 18..19 || b == 51 && c == 100) || a == 203 && b == 0 && c == 113)
}
