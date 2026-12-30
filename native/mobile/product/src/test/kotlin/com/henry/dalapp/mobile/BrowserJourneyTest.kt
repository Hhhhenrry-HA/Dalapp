package com.henry.dalapp.mobile

import androidx.compose.ui.semantics.*
import com.henry.dalapp.R
import com.henry.dalapp.network.BrowserProfiles
import com.henry.dalapp.network.SiteGrant
import com.henry.dalapp.network.browserSettings
import com.henry.dalapp.network.changeLogin
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

internal class BrowserJourneyTest : OriginalScreenJourney() {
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
