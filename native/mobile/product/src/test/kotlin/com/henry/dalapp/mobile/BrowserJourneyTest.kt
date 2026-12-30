package com.henry.dalapp.mobile

import androidx.compose.ui.semantics.*
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.R
import com.henry.dalapp.network.BrowserProfiles
import com.henry.dalapp.network.SiteGrant
import com.henry.dalapp.network.browserCall
import com.henry.dalapp.network.browserSettings
import com.henry.dalapp.network.changeLogin
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.OkHttp
import org.junit.Assert.*
import org.junit.Test

internal class BrowserJourneyTest : OriginalScreenJourney() {
    @Test fun coldSweepKeepsOnlyTheCurrentLoginAndResumesTheConfirmedClear() {
        // Robolectric needs an application context for OkHttp's Android
        // public-suffix asset, used by the real JNI site-clear path.
        OkHttp.initialize(ApplicationProvider.getApplicationContext())
        val original = home(true).use { h ->
            val resident = AndroidResident { h }
            runBlocking {
                assertEquals(JsonNull, resident.browserCall("profile_cleanup"))
                val before = resident.browserSettings()
                val next = resident.browserCall("clear") { put("revision", before.revision) }.jsonObject
                resident.browserCall("erase") {
                    put("revision", next.getValue("revision"))
                    put("site", "example.org")
                    put("input", "example.org")
                }
                before.profile
            }
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            runBlocking {
                val pending = Json.decodeFromJsonElement<BrowserProfiles>(resident.browserCall("profile_cleanup"))
                assertEquals("example.org", pending.clearing?.site)
                assertTrue(pending.grants.isEmpty())
                val old = resident.browserCall("retired_profiles") {
                    putJsonArray("names") { add(original); add(pending.profile); add("other") }
                }
                assertEquals(buildJsonArray { add(original) }, old)
            }
        }
    }

    // Without WebView, losing the ability to revoke would give a friend access
    // when it returns. Revocation must not sign out the owner or affect a peer.
    @Test fun revokeOneFriendWithoutWebViewAndKeepTheOtherAfterReopening() {
        val first = "A校对"
        val second = "B编辑"
        val site = "https://books.example.org"
        val saved = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            runBlocking {
                val login = resident.browserSettings()
                BrowserProfiles(login.profile, 1, login.enabled, listOf(
                    SiteGrant(models.create(first), site),
                    SiteGrant(models.create(second), site),
                ))
            }
        }
        // Simulate two earlier visits, not a new permission from the settings page.
        resources["!browser"] = Json.encodeToString(saved).encodeToByteArray()
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                button(getString(R.string.web_tool_name))
                await { has(first) && has(second) }
                val revoke = getString(R.string.browser_access_revoke)
                val question = getString(R.string.browser_access_revoke_hint, first, site)
                fun confirm() {
                    button(revoke)
                    await {
                        val dialog = roots().map { it.semanticsOwner.rootSemanticsNode.tree() }
                            .firstOrNull { tree -> tree.any { node ->
                                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == question } == true
                            } }
                        dialog?.filter { it.config.getOrNull(SemanticsProperties.Text)?.any { label -> label.text == revoke } == true }
                            ?.mapNotNull { it.config.getOrNull(SemanticsActions.OnClick)?.action }?.singleOrNull()?.invoke() == true
                    }
                }
                failWrite = true
                confirm()
                await { has(getString(R.string.web_problem)) }
                assertEquals(saved.grants.toSet(), runBlocking { resident.browserSettings() }.grants.toSet())
                failWrite = false
                confirm()
                await { !has(first) && has(second) }
            }
            assertThrows(NativeBinding.Failure::class.java) {
                runBlocking { resident.changeLogin(saved, "revoke", grant = saved.grants.last()) }
            }
        }
        home(false).use { h ->
            val reopened = runBlocking { AndroidResident { h }.browserSettings() }
            assertEquals(saved.profile, reopened.profile)
            assertEquals(listOf(saved.grants.last()), reopened.grants)
        }
        assertTrue(calls.isEmpty())
    }
}
