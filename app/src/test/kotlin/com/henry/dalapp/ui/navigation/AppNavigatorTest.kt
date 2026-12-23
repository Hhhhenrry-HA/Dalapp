package com.henry.dalapp.ui.navigation

import com.henry.dalapp.feature.chat.SystemDestination
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.ui.screens.settingsSections
import org.junit.Assert.*
import org.junit.Test

class AppNavigatorTest {
    @Test fun manualActionsHaveOneExplicitTarget() {
        val nav = AppNavigator()
        nav.navigate(Route.Workspace("a", null))
        nav.navigate(Route.Workspace("b", null))
        nav.navigate(Route.Terminal(null, "server"))
        nav.back()
        assertEquals(Route.Workspace("b", null), nav.current)
        nav.back()
        assertEquals(Route.Workspace("a", null), nav.current)
        assertTrue(runCatching { Route.Workspace(null, null) }.isFailure)
        assertTrue(runCatching { Route.Terminal("a", "server") }.isFailure)
    }

    @Test fun switchTabsWithoutStackingAndReturnFromEveryChatToMessages() {
        val nav = AppNavigator()
        assertEquals(Route.Messages, nav.current)
        nav.navigate(Route.Me)
        nav.navigate(Route.Contacts)
        nav.navigate(Route.Contacts)
        assertEquals(listOf(Route.Messages, Route.Contacts), nav.backStack)
        nav.navigate(Route.Contact("a"))
        nav.openChat("a")
        assertEquals(listOf(Route.Messages, Route.Chat("a")), nav.backStack)
        nav.navigate(Route.Presets("a"))
        nav.back()
        assertEquals(Route.Chat("a"), nav.current)
        nav.openChat("b")
        nav.back()
        assertEquals(Route.Messages, nav.current)
        nav.navigate(Route.Me)
        nav.navigate(Route.Search())
        nav.openChat("group:g", "hit")
        nav.back()
        assertEquals(Route.Messages, nav.current)
        assertNull(nav.location)
        nav.back()
        assertEquals(listOf(Route.Messages), nav.backStack)
    }

    @Test fun removingAContactClosesOnlyItsOwnProfileAndChat() {
        val nav = AppNavigator()
        nav.navigate(Route.Contacts)
        nav.openChat("a", "one")
        nav.navigate(Route.Contact("a"))
        nav.removed("b")
        assertEquals(Route.Contact("a"), nav.current)
        nav.removed("a")
        assertEquals(Route.Messages, nav.current)
        assertNull(nav.location)
    }

    @Test fun deferredDeletionRemovesOwnedChildrenButLeavesAnUnrelatedEditorAlone() {
        val nav = AppNavigator()
        nav.openChat("a")
        nav.navigate(Route.Contact("a"))
        nav.navigate(Route.Search("a"))
        nav.navigate(Route.Presets("b"))
        nav.removed("a")
        assertEquals(listOf(Route.Messages, Route.Presets("b")), nav.backStack)
    }

    @Test fun positionsAreScopedToTheirDestinationAndConsumedOnlyOnce() {
        val nav = AppNavigator()
        val remote = HostedId(java.util.UUID.randomUUID().toString(), java.util.UUID.randomUUID().toString()).key
        assertEquals(SystemDestination.HOST, Route.Chat(remote).destination)
        assertEquals(SystemDestination.GROUP, Route.Chat("group:a").destination)
        assertEquals(SystemDestination.PHONE, Route.Chat("a").destination)
        nav.navigate(Route.Search())
        nav.openChat("group:a", "one")
        nav.openChat(remote, "two")
        nav.located("group:a", "one")
        nav.located(remote, "old")
        assertEquals(remote to "two", nav.location)
        nav.located(remote, "two")
        assertNull(nav.location)
        nav.openChat(remote, "three")
        nav.back()
        assertNull(nav.location)
        assertEquals(Route.Messages, nav.current)
    }

    @Test fun delayedLookupCannotUndoNewerNavigationOrBack() {
        val nav = AppNavigator()
        val one = nav.beginLookup()
        val two = nav.beginLookup()
        assertFalse(one())
        assertTrue(two())
        nav.openChat("b")
        nav.back()
        assertFalse(two())
        nav.navigate(Route.Me)
        val delayed = nav.beginLookup()
        nav.back()
        assertFalse(delayed())
    }

    @Test fun globalSettingsDoNotOfferImplicitAssistantEditors() {
        val pages = settingsSections.flatMap { section -> section.entries.map { it.destination } }
        assertEquals(pages.distinct(), pages)
        val expected = setOf(Route.Presets(), Route.ImageGeneration, Route.Speech, Route.DeliverResponse,
            Route.WebSearch, Route.BrowserSettings, Route.Skills, Route.Mcp, Route.Diagnostics, Route.Backup,
            Route.Appearance, Route.TaskAlerts, Route.SystemIntegration)
        assertEquals(expected, pages.toSet())
        val nav = AppNavigator()
        nav.navigate(Route.Me)
        nav.navigate(Route.Settings)
        pages.forEach { entry ->
            nav.navigate(entry)
            nav.back()
            assertEquals(Route.Settings, nav.current)
        }
        nav.back()
        assertEquals(Route.Me, nav.current)
    }

    @Test fun openingRunReusesTaskCenterAndDoesNotReenterNotificationSettings() {
        val nav = AppNavigator()
        nav.openChat("a")
        nav.navigate(Route.Tasks(assistantId = "a"))
        nav.navigate(Route.TaskAlerts)
        nav.openTaskRun("run-1")
        assertEquals(listOf(Route.Messages, Route.Chat("a"), Route.Tasks("run-1")), nav.backStack)
        nav.openTaskRun("run-1")
        nav.navigate(Route.TaskJournal("log"))
        nav.back()
        assertEquals(Route.Tasks("run-1"), nav.current)
        nav.navigate(Route.TaskJournal("log"))
        nav.openTaskRun("run-2")
        assertEquals(listOf(Route.Messages, Route.Chat("a"), Route.Tasks("run-2")), nav.backStack)
        nav.back()
        assertEquals(Route.Chat("a"), nav.current)
    }

    @Test fun openingRunFromAnotherPagePreservesItsBackDestination() {
        val nav = AppNavigator()
        nav.navigate(Route.Settings)
        nav.openTaskRun("run-1")
        assertEquals(Route.Tasks("run-1"), nav.current)
        nav.back()
        assertEquals(Route.Settings, nav.current)
    }
}
