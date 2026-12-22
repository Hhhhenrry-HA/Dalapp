package com.henry.dalapp.feature.chat.browser

import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttp
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BrowserPermissionTest {
    @Before fun initializeHttp() {
        // OkHttp's Android public-suffix database uses application assets, not JVM resources.
        OkHttp.initialize(ApplicationProvider.getApplicationContext())
    }
    private fun access(url: String, mode: String? = null, owner: String = "a", network: Boolean = false,
                       saving: Boolean = true, grants: Set<SiteGrant> = emptySet()) = BrowserAccess.resolve(owner, buildJsonObject {
        put("url", url)
        if (mode != null) put("mode", mode)
        put("privateNetwork", network)
    }, saving, grants::contains)

    @Test fun permissionIsExactAndDoesNotFollowRedirectsOrApplyToIncognitoOrIntranet() {
        val url = "https://EXAMPLE.org:443/path?q=private"
        val grant = SiteGrant("a", "https://example.org")
        val grants = setOf(grant)
        val granted = access(url, grants = grants)
        assertEquals(grant, granted.grant)
        assertEquals(BrowserMode.INTERACTIVE, granted.mode)
        assertFalse(granted.needsApproval)
        assertTrue(granted.allowsMainFrame("https://example.org/another"))
        for (other in listOf("http://example.org", "https://example.org:8443", "https://foo.example.org", "https://example.org.com")) {
            assertFalse(granted.allowsMainFrame(other))
            assertTrue(access(other, "interactive", grants = grants).needsApproval)
        }
        assertTrue(access(url, "interactive", owner = "b", grants = grants).needsApproval)
        assertTrue(access(url, "interactive", saving = false, grants = grants).needsApproval)
        assertTrue(access(url, "incognito", grants = grants).needsApproval)
        assertTrue(access(url, network = true, grants = grants).needsApproval)
        assertNull(access(url, network = true, grants = grants).grant)
        assertNull(access("https://127.0.0.1", "interactive").grant)
        assertEquals(BrowserMode.PUBLIC, access(url, "public", grants = grants).mode)
        assertEquals("example.co.uk", deletionSite("https://sub.example.co.uk/path"))
        assertNull(deletionSite("co.uk"))
    }

    @Test fun firstSharedLoginIsOriginBoundBeforeAnyGrantIsRemembered() {
        val url = "https://example.org/login?private=token"
        val first = access(url, "interactive")
        assertTrue(first.needsApproval)
        val remembered = access(url, grants = setOf(checkNotNull(first.grant)))
        assertFalse(remembered.needsApproval)
        for (page in listOf(first, remembered)) {
            assertEquals("https://example.org", page.restrictedOrigin)
            assertTrue(page.allowsMainFrame("https://EXAMPLE.org:443/account"))
            for (target in listOf("https://sso.example.org", "https://example.org:8443", "http://example.org", "about:blank", null)) {
                assertFalse(page.allowsMainFrame(target))
            }
        }
    }

    @Test fun nonRememberableSharedLoginStaysScopedButTemporaryLoginCanFollowSso() {
        val intranet = access("https://192.168.1.1:8443/sign-in", network = true)
        assertTrue(intranet.needsApproval)
        assertNull(intranet.grant)
        assertTrue(intranet.allowsMainFrame("https://192.168.1.1:8443/settings"))
        assertFalse(intranet.allowsMainFrame("https://192.168.1.1/settings"))

        val url = "https://example.org/login"
        for (temporary in listOf(access(url, "incognito"), access(url, "interactive", saving = false))) {
            assertTrue(temporary.needsApproval)
            assertNull(temporary.restrictedOrigin)
            assertNull(temporary.grant)
            assertTrue(temporary.allowsMainFrame("https://sso.example.org/login"))
        }
    }

    @Test fun nativeAccessAndSubmissionsRequireConsentEvenForOneShotReads() {
        for (op in listOf(BrowserOp.OPEN, BrowserOp.READ, BrowserOp.CAPTURE)) {
            val url = "https://example.org"
            assertFalse(op.requiresConsent(buildJsonObject {}, access(url)))
            assertTrue(op.requiresConsent(buildJsonObject {}, access(url, "interactive")))
        }
        for (action in listOf("click", "input", "key", "select", "drag", "reload", "unknown")) {
            assertTrue(BrowserOp.ACT.requiresConsent(buildJsonObject { put("action", action) }))
        }
        assertTrue(BrowserOp.FILES.requiresConsent(buildJsonObject { put("action", "upload") }))
        assertFalse(BrowserOp.ACT.requiresConsent(buildJsonObject { put("action", "wait") }))
    }

    @Test fun pickerConfirmationUsesSiteInsteadOfPrivateUrlComponents() {
        assertEquals("https://example.org", "https://EXAMPLE.org:443/private?key=x#frag".siteOrigin())
        assertEquals("https://example.org:8443", "https://example.org:8443/page".siteOrigin())
        assertNull("content://example.org/a".siteOrigin())
        assertNull("file:///data/local".siteOrigin())
    }

    @Test fun invalidViewportOrDocumentCannotBeRendered() {
        assertThrows(IllegalArgumentException::class.java) { buildJsonObject { put("width", MAX_VIEW_SIDE+1) }.side("width", DEFAULT_WIDTH) }
        assertThrows(IllegalArgumentException::class.java) { offlineDocument("html", " ") }
        assertThrows(IllegalArgumentException::class.java) { offlineDocument("svg", "x".repeat(MAX_BROWSER_SOURCE + 1)) }
    }
}
