package com.henry.dalapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.Instant

class InitialRootReconnectTest {
    private val root = "https://device.example/"
    private val now = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()

    private fun InitialRootReconnect.wait(
        status: Int = 503,
        url: String = root,
        method: String = "GET",
        redirected: Boolean = false,
        requestHeaders: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        retries: Int = 0,
    ) = delayMillis(status, url, method, redirected, requestHeaders, headers, retries, now)

    @Test fun temporaryErrorsHaveOnlyThreeBoundedRetries() {
        for (status in listOf(500, 502, 503, 504, -2, -6, -7, -8)) {
            val policy = InitialRootReconnect(root, root, false)
            policy.pageStarted(root)
            assertEquals(1_000L, policy.wait(status = status, retries = 0))
            assertEquals(2_000L, policy.wait(status = status, retries = 1))
            assertEquals(4_000L, policy.wait(status = status, retries = 2))
            assertNull(policy.wait(status = status, retries = 3))
            assertNull(policy.wait(status = status, retries = -1))
        }
    }

    @Test fun tlsAuthPairingAndOtherErrorsNeverRetry() {
        for (status in listOf(200, 301, 401, 403, 404, 408, 429, 501, 505, -1, -3, -4, -5, -9, -10, -11, -12, -13, -14, -15)) {
            assertNull("status=$status", InitialRootReconnect(root, root, false).wait(status = status))
        }
    }

    @Test fun ordinarySameOriginCookiesAreNotCopiedOrRejected() {
        assertEquals(1_000L, InitialRootReconnect(root, root, false).wait(
            requestHeaders = mapOf("Cookie" to "ordinary-session-cookie")))
    }

    @Test fun loginLinksCredentialsAndNonRootDocumentsCannotRetry() {
        for (url in listOf(root + "?token=one-time", root + "#token=secret", root + "login", root + "?", "https://u:p@device.example/")) {
            assertNull(url, InitialRootReconnect(root, url, false).wait())
            assertNull(url, InitialRootReconnect(url, url, false).wait(url = url))
        }
        assertNull(InitialRootReconnect(root, root, true).wait())
        for (headers in listOf(mapOf("aUtHoRiZaTiOn" to "Bearer fixture"), mapOf("Proxy-Authorization" to "fixture"))) {
            val policy = InitialRootReconnect(root, root, false)
            assertNull(policy.wait(requestHeaders = headers))
            assertNull(policy.wait()) // unsafe observations permanently revoke eligibility
        }
    }

    @Test fun redirectsPostAndSubsequentNavigationsCannotBecomeEligibleAgain() {
        for (method in listOf("POST", "PUT", "HEAD", "get")) {
            val policy = InitialRootReconnect(root, root, false)
            assertNull(policy.wait(method = method))
            assertNull(policy.wait())
        }
        val redirect = InitialRootReconnect(root, root, false)
        assertNull(redirect.wait(redirected = true))
        assertNull(redirect.wait())
        val path = InitialRootReconnect(root, root, false)
        path.pageStarted(root + "login")
        assertNull(path.wait())
        val next = InitialRootReconnect(root, root, false)
        next.pageStarted(root)
        next.pageStarted(root)
        assertNull(next.wait())
        val wrongRequest = InitialRootReconnect(root, root, false)
        assertNull(wrongRequest.wait(url = "https://elsewhere.example/"))
        assertNull(wrongRequest.wait())
    }

    @Test fun displayingOrCommittingAnyPagePermanentlyDisablesRecovery() {
        val policy = InitialRootReconnect(root, root, false)
        policy.pageStarted(root)
        policy.disable()
        assertNull(policy.wait())
    }

    @Test fun retryAfterSecondsAndHttpDateAreNeverShortened() {
        val policy = InitialRootReconnect(root, root, false)
        assertEquals(12_000L, policy.wait(headers = mapOf("retry-after" to "12")))
        assertEquals(30_000L, policy.wait(headers = mapOf("Retry-After" to "30")))
        assertEquals(4_000L, policy.wait(retries = 2, headers = mapOf("Retry-After" to "0")))
        assertEquals(1_000L, policy.wait(headers = mapOf("Retry-After" to "Thu, 17 Dec 2026 05:59:59 GMT")))
        assertEquals(15_000L, policy.wait(headers = mapOf("Retry-After" to "Thu, 17 Dec 2026 06:00:15 GMT")))
    }

    @Test fun longUnknownAndMalformedRetryAfterRequireManualAction() {
        for (header in listOf("31", "999999999999999999999999", "-1", "1.5", "", "tomorrow", "3, 4",
                "Thu, 17 Dec 2026 06:00:31 GMT")) {
            assertNull(header, InitialRootReconnect(root, root, false).wait(headers = mapOf("Retry-After" to header)))
        }
    }

    @Test fun schedulerRequiresAnUnshownVisibleResumedPageAndStopsAtTheLimit() {
        assertTrue(canReconnectInitialRoot(true, false, true, true, true, 0))
        assertTrue(canReconnectInitialRoot(true, false, true, true, null, 2))
        assertFalse(canReconnectInitialRoot(false, false, true, true, true, 0))
        assertFalse(canReconnectInitialRoot(true, true, true, true, true, 0))
        assertFalse(canReconnectInitialRoot(true, false, false, true, true, 0))
        assertFalse(canReconnectInitialRoot(true, false, true, false, true, 0))
        assertFalse(canReconnectInitialRoot(true, false, true, true, false, 0))
        assertFalse(canReconnectInitialRoot(true, false, true, true, true, 3))
        assertFalse(canReconnectInitialRoot(true, false, true, true, true, -1))
    }
}
