package com.henry.dalapp

import org.junit.Assert.*
import org.junit.Test

class WebLaunchTest {
    @Test fun launchOnceThenRetryWithRootOnly() {
        val url = "https://example.org:8443/?token=test-AB_1%2B"
        val launch = WebLaunch.parse(" $url ")!!
        assertEquals("example.org:8443", launch.label)
        assertEquals("https://example.org:8443/", launch.root)
        assertEquals(url, launch.takeUrl())
        assertEquals(launch.root, launch.takeUrl())
    }

    @Test fun existingLoginCanUseRoot() {
        assertEquals("https://example.org/", WebLaunch.parse("https://example.org")!!.takeUrl())
    }

    @Test fun privateIpv4SupportsDirectAddressesAndOneTimeLogin() {
        for (ip in listOf("10.0.2.2", "172.16.0.1", "172.31.255.254", "192.168.1.20")) {
            val root = "http://$ip:54027/"
            assertEquals(root, WebLaunch.parse("$ip:54027")!!.root)
            val launch = WebLaunch.parse("${root}?token=test")!!
            assertEquals("${root}?token=test", launch.takeUrl())
            assertEquals(root, launch.takeUrl())
            assertEquals("https://$ip/", WebLaunch.parse("https://$ip")!!.root)
        }
    }

    @Test fun permissionCheckUsesOnlyHostAndLeavesLoginForFirstLoad() {
        val link = "https://192.168.0.85:4353/?token=one-use"
        val launch = WebLaunch.parse(link)!!
        assertEquals("192.168.0.85", launch.address.host)
        assertNull(launch.address.query)
        assertTrue(launch.hasToken)
        assertEquals(link, launch.takeUrl())
        assertEquals("https://192.168.0.85:4353/", launch.takeUrl())
        assertNull(WebLaunch.parse("http://orangepi.local:4353/"))
    }

    @Test fun rejectPublicAndAmbiguousHttpHosts() {
        for (host in listOf("172.15.1.1", "172.32.1.1", "192.169.1.1", "10.0.0.1.example.org",
            "192.168.1.1@site.org", "10.1.2.256", "10.00.0.1", "8.8.8.8")) {
            assertNull(host, WebLaunch.parse("http://$host/?token=test"))
        }
    }

    @Test fun rejectAmbiguousOrInsecureLinks() {
        listOf("http://example.org/?token=x", "https://user@example.org/?token=x",
            "https://example.org/sub/?token=x", "https://example.org/#token=x",
            "https://example.org/?token=", "https://example.org/?token=%20",
            "https://example.org/?token=x&token=y", "https://example.org/?other=x",
            "https://example.org/?token=x&other=y").forEach { assertNull(WebLaunch.parse(it)) }
    }
}
