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

    @Test fun rejectAmbiguousOrInsecureLinks() {
        listOf("http://example.org/?token=x", "https://user@example.org/?token=x",
            "https://example.org/sub/?token=x", "https://example.org/#token=x",
            "https://example.org/?token=", "https://example.org/?token=%20",
            "https://example.org/?token=x&token=y", "https://example.org/?other=x",
            "https://example.org/?token=x&other=y").forEach { assertNull(WebLaunch.parse(it)) }
    }
}
