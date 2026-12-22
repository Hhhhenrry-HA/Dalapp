package com.henry.dalapp.feature.chat.browser

import okhttp3.Dns
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException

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

    private fun ip(value: String): InetAddress = InetAddress.getByName(value)

    private fun policy(allowPrivate: Boolean, vararg addresses: String, local: Set<InetAddress> = emptySet()) =
        BrowserAddressPolicy(allowPrivate, object : Dns {
            override fun lookup(hostname: String) = addresses.map(::ip)
        }, { local })
}
