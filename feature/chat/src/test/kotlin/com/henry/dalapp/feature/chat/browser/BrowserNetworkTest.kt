package com.henry.dalapp.feature.chat.browser

import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.network.CancellableDns
import com.henry.dalapp.network.DnsLookupScope
import com.henry.dalapp.network.NetworkRoute
import okhttp3.Dns
import okhttp3.OkHttp
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class BrowserNetworkTest {
    @Test fun publicAndLocalUrlsHaveSeparateSyntaxBoundaries() {
        val browser = BrowserNetwork(BrowserAccess(BrowserMode.PUBLIC))
        val local = BrowserNetwork(BrowserAccess(BrowserMode.OFFLINE))
        browser.checkUrl("https://unresolved.invalid/path?q=1")
        local.checkUrl(MERMAID_SCRIPT_URL)
        local.checkUrl(ECHARTS_SCRIPT_URL)
        for (url in listOf("file:///a", "https:///missing-host", "https://user:pass@example.org", "http://a%2eb/", "http://example.org\\path")) {
            assertThrows(IllegalArgumentException::class.java) { browser.checkUrl(url) }
        }
        assertThrows(IllegalArgumentException::class.java) { browser.checkUrl(MERMAID_SCRIPT_URL) }
        assertThrows(IllegalArgumentException::class.java) { local.checkUrl("$MERMAID_SCRIPT_URL?modified=1") }
        assertThrows(IllegalArgumentException::class.java) { local.checkUrl("https://example.org/dalapp-browser/mermaid.min.js") }
    }

    @Test fun defaultRejectsMixedRepliesAndAllNonpublicDestinations() {
        val publicIp = "93.184.216.34"
        assertEquals(listOf(ip(publicIp)), policy(false, publicIp).lookup("example.invalid"))
        for (nonpublic in listOf("0.0.0.0", "127.9.0.1", "::1", "::ffff:127.0.0.1", "169.254.169.254", "168.63.129.16",
            "100.100.100.200", "172.20.5.4", "10.20.1.4", "192.168.1.2", "198.18.0.1", "fd12::1", "fe80::1",
            "64:ff9b::7f00:1", "2002:7f00:1::1", "224.0.0.1")) {
            assertThrows(nonpublic, UnknownHostException::class.java) { policy(false, publicIp, nonpublic).lookup("example.invalid") }
        }
        assertThrows(UnknownHostException::class.java) {
            policy(false, publicIp, local = setOf(ip(publicIp))).lookup("example.invalid")
        }
    }

    @Test fun explicitPrivateAccessDoesNotGrantMetadataOrLinkLocal() {
        val privateIp = "192.168.0.20"
        assertEquals(listOf(ip(privateIp)), policy(true, privateIp).lookup("example.invalid"))
        assertThrows(UnknownHostException::class.java) { policy(true, privateIp).lookup("metadata.google.internal.") }
        for (blocked in listOf("169.254.169.254", "100.100.100.200", "168.63.129.16", "fd00:ec2::254", "fd20:ce::254")) {
            assertThrows(blocked, UnknownHostException::class.java) { policy(true, blocked).lookup("example.invalid") }
        }
    }

    @Test fun redirectParsingCannotIntroduceCredentialsOrChangeScheme() {
        val base = browserHttpUrl("https://example.org/sub/a")
        assertEquals("https://example.org/file", resolveDownloadRedirect(base, "../file").toString())
        assertEquals("https://example.org/sub/a?tag=1", resolveDownloadRedirect(base, "?tag=1").toString())
        assertThrows(IllegalArgumentException::class.java) { resolveDownloadRedirect(base, "file:///tmp/a") }
        assertThrows(IOException::class.java) { resolveDownloadRedirect(base, "//other:pass@127.0.0.1/a") }
    }

    @Test fun downloadAcceptsExactLimitAndRejectsOneExtraByteRegardlessOfHeaders() {
        val bytes = byteArrayOf(1, 2, 3)
        assertArrayEquals(bytes, readBrowserDownload(ByteArrayInputStream(bytes), limit = 3))
        assertThrows(IOException::class.java) { readBrowserDownload(ByteArrayInputStream(bytes), limit = 2) }
        assertThrows(IOException::class.java) { readBrowserDownload(ByteArrayInputStream(ByteArray(0)), limit = 3) }
    }

    @Test fun syntheticAddressExceptionIsBoundToDomainAndCannotMaskPrivateReplies() {
        val synthetic = "198.18.0.3"
        val vpnDns = policy(false, synthetic, "93.184.216.34")
        assertEquals(listOf(ip(synthetic), ip("93.184.216.34")), vpnDns.lookup("example.org", allowSynthetic = true))
        assertEquals(BrowserNetworkProblem.UNVERIFIABLE_ADDRESS,
            assertThrows(BrowserDnsPolicyException::class.java) { vpnDns.lookup(synthetic, allowSynthetic = true) }.problem)
        for (blocked in listOf("192.168.0.20", "169.254.169.254")) {
            assertEquals(BrowserNetworkProblem.POLICY, assertThrows(BrowserDnsPolicyException::class.java) {
                policy(false, synthetic, blocked).lookup("example.org", allowSynthetic = true)
            }.problem)
        }
    }

    @Test fun systemProxySelectionPinsFirstRouteIncludingExplicitBypass() {
        val url = browserHttpUrl("https://example.org/path")
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("localhost", 7890))
        assertEquals(proxy, browserSystemProxy(url, routes(proxy, Proxy.NO_PROXY)))
        assertEquals(Proxy.NO_PROXY, browserSystemProxy(url, routes(Proxy.NO_PROXY, proxy)))
        val socks = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("localhost", 7891))
        assertEquals(BrowserNetworkProblem.UNSUPPORTED_PROXY, assertThrows(BrowserNetworkException::class.java) {
            browserSystemProxy(url, routes(socks, Proxy.NO_PROXY))
        }.problem)
    }

    @Test fun redirectedDocumentMatchesOnlyFinalUrlWithoutFragment() {
        val original = browserHttpUrl("http://example.org/start#anchor")
        val redirected = browserRedirectDestination(original, "https://example.net/sub/a?k=secret")
        assertEquals("https://example.net/sub/a?k=secret#anchor", redirected.toString())
        assertEquals(false, sameBrowserDocument(original, redirected))
        assertEquals(true, sameBrowserDocument(redirected, browserHttpUrl("https://example.net/sub/a?k=secret")))
        assertEquals(false, sameBrowserDocument(redirected, browserHttpUrl("https://example.net/sub/a")))
        assertEquals(BrowserNetworkProblem.REDIRECT, assertThrows(BrowserNetworkException::class.java) {
            browserRedirectDestination(redirected, "http://example.net/downgrade")
        }.problem)
    }

    @Test fun networkFailureTypesDoNotExposeRawMessagesOrInventHttpStatus() {
        val sensitive = "https://user:secret@example.org/?token=private"
        for ((source, expected) in listOf(
            UnknownHostException(sensitive) to BrowserNetworkProblem.DNS,
            BrowserDnsPolicyException(BrowserNetworkProblem.POLICY) to BrowserNetworkProblem.POLICY,
            SocketTimeoutException(sensitive) to BrowserNetworkProblem.TIMEOUT,
            SSLHandshakeException(sensitive) to BrowserNetworkProblem.TLS,
            IOException(sensitive) to BrowserNetworkProblem.CONNECTION,
        )) {
            val failure = source.browserNetworkFailure()
            assertEquals(expected, failure.problem)
            assertEquals(null, failure.httpStatus)
            assertEquals(expected.text, failure.message)
        }
        assertEquals("HTTP 403", BrowserNetworkException(BrowserNetworkProblem.HTTP, 403).message)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BrowserProxyDnsTest {
    @Before fun initializeHttp() {
        OkHttp.initialize(ApplicationProvider.getApplicationContext())
    }

    @Test fun independentDnsChecksBothFamiliesBeforeReturningAnyAddress() {
        val lookups = mutableListOf<Pair<String, Int>>()
        val resolver = browserDohDns { host, type ->
            lookups += host to type
            if (type == 1) dohRecord(type, "93.184.216.34") else dohRecord(type, "fd00:ec2::254")
        }
        val checked = BrowserAddressPolicy(false, resolver) { emptySet() }
        val failure = assertThrows(BrowserDnsPolicyException::class.java) { checked.lookup("example.org") }
        assertEquals(BrowserNetworkProblem.POLICY, failure.problem)
        assertEquals(listOf("example.org" to 1, "example.org" to 28), lookups)
    }

    @Test fun independentDnsNeverQueriesForLiteralsOrInternalNames() {
        val resolver = browserDohDns { _, _ -> error("Unexpected resolver query") }
        val checked = BrowserAddressPolicy(false, resolver) { emptySet() }
        assertEquals(listOf(ip("93.184.216.34")), checked.lookup("93.184.216.34"))
        for (host in listOf("127.0.0.1", "::ffff:127.0.0.1", "100.100.100.200", "local.internal", "metadata.google.internal")) {
            assertThrows(host, BrowserDnsPolicyException::class.java) { checked.lookup(host) }
        }
    }

    @Test fun splitDnsIsExclusiveAndDoesNotBypassTheBrowserAddressPolicy() {
        val local = mutableListOf<String>()
        val remote = mutableListOf<String>()
        val domestic = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                local += hostname
                return when (hostname) {
                    "ok.example.cn" -> listOf(ip("223.5.5.5"))
                    "bad.example.cn" -> listOf(ip("223.5.5.5"), ip("192.168.1.7"))
                    else -> throw UnknownHostException()
                }
            }
        }
        val dns = browserDohDns(direct = { host -> domestic.takeIf { host.endsWith(".cn") } }) { host, type ->
            remote += host
            if (type == 1) dohRecord(type, "93.184.216.34") else """{"Status":0}"""
        }
        val checked = BrowserAddressPolicy(false, dns) { emptySet() }
        assertEquals(listOf(ip("223.5.5.5")), checked.lookup("ok.example.cn"))
        assertThrows(BrowserDnsPolicyException::class.java) { checked.lookup("bad.example.cn") }
        assertThrows(UnknownHostException::class.java) { checked.lookup("error.example.cn") }
        assertThrows(BrowserDnsPolicyException::class.java) { checked.lookup("metadata.example.cn") }
        assertEquals(listOf(ip("93.184.216.34")), checked.lookup("example.org"))
        assertEquals(listOf("ok.example.cn", "bad.example.cn", "error.example.cn"), local)
        assertEquals(listOf("example.org", "example.org"), remote)
    }

    @Test fun onlyApprovedNativePagesCanUseGatewayLanPreflight() {
        val gateway = InetSocketAddress("127.0.0.1", 18531)
        val lookups = mutableListOf<String>()
        val resolver = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookups += hostname
                return listOf(ip("192.168.1.7"))
            }
        }
        try {
            NetworkRoute.install(gateway, directDns = { resolver.takeIf { _ -> it == "nas.local" } })
            val approved = BrowserNetwork(BrowserAccess(BrowserMode.INTERACTIVE, privateNetwork = true))
            val unapproved = BrowserNetwork(BrowserAccess(BrowserMode.INTERACTIVE))
            val anonymous = BrowserNetwork(BrowserAccess(BrowserMode.PUBLIC, privateNetwork = true))
            try {
                approved.checkRemote("https://nas.local/")
                for (blocked in listOf(unapproved, anonymous)) {
                    assertEquals(BrowserNetworkProblem.POLICY, assertThrows(BrowserNetworkException::class.java) {
                        blocked.checkRemote("https://nas.local/")
                    }.problem)
                }
                // No LAN split route: do not send a .local name to the proxy resolver.
                assertEquals(BrowserNetworkProblem.POLICY, assertThrows(BrowserNetworkException::class.java) {
                    approved.checkRemote("https://unclassified.local/")
                }.problem)
                assertEquals(listOf("nas.local"), lookups)
            } finally {
                listOf(approved, unapproved, anonymous).forEach(BrowserNetwork::close)
            }
        } finally {
            NetworkRoute.install(null)
        }
    }

    @Test fun closingPageClosesItsScopeInTheSharedResolverButLeavesAnotherPageOpen() {
        val gateway = InetSocketAddress("127.0.0.1", 18532)
        val scopes = mutableListOf<DnsLookupScope>()
        val resolver = object : CancellableDns {
            override fun lookup(hostname: String, scope: DnsLookupScope?): List<InetAddress> {
                scopes += checkNotNull(scope)
                return listOf(ip("223.5.5.5"))
            }
        }
        try {
            NetworkRoute.install(gateway, directDns = { resolver })
            val access = BrowserAccess(BrowserMode.INTERACTIVE)
            val first = BrowserNetwork(access)
            val second = BrowserNetwork(access)
            try {
                first.checkRemote("https://example.cn/")
                second.checkRemote("https://example.cn/")
                first.close()
                assertThrows(UnknownHostException::class.java) { scopes[0].ensureOpen() }
                scopes[1].ensureOpen()
                second.checkRemote("https://example.cn/")
                assertEquals(scopes[1], scopes[2])
            } finally {
                first.close()
                second.close()
            }
        } finally {
            NetworkRoute.install(null)
        }
    }

    @Test fun independentDnsRejectsMalformedOrFailedResolverReplies() {
        val aReply = dohRecord(1, "93.184.216.34")
        for (badReply in listOf("""{"Status":2}""", dohRecord(28, "metadata.example.org"))) {
            val resolver = browserDohDns { _, type -> if (type == 1) aReply else badReply }
            assertThrows(UnknownHostException::class.java) { resolver.lookup("example.org") }
        }
    }

    private fun dohRecord(type: Int, address: String) = """{"Status":0,"Answer":[{"type":$type,"data":"$address"}]}"""
}

private fun routes(vararg choices: Proxy) = object : ProxySelector() {
    override fun select(uri: URI) = choices.toMutableList()
    override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
}

private fun ip(value: String): InetAddress = InetAddress.getByName(value)

private fun policy(allowPrivate: Boolean, vararg addresses: String, local: Set<InetAddress> = emptySet()) =
    BrowserAddressPolicy(allowPrivate, object : Dns {
        override fun lookup(hostname: String) = addresses.map(::ip)
    }, { local })
