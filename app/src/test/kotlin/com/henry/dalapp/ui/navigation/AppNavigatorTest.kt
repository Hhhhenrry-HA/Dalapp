package com.henry.dalapp.ui.navigation

import com.henry.dalapp.ui.screens.settingsSections
import org.junit.Assert.assertEquals
import org.junit.Test

/** 返回栈规则与改版前的 enum 导航保持一致。 */
class AppNavigatorTest {
    @Test
    fun manualActionsHaveOneExplicitTarget() {
        val nav = AppNavigator()
        nav.navigate(Route.Workspace("a", null))
        nav.navigate(Route.Workspace("b", null))
        nav.navigate(Route.Terminal(null, "server"))
        nav.back()
        assertEquals(Route.Workspace("b", null), nav.current)
        nav.back()
        assertEquals(Route.Workspace("a", null), nav.current)
        org.junit.Assert.assertTrue(runCatching { Route.Workspace(null, null) }.isFailure)
        org.junit.Assert.assertTrue(runCatching { Route.Terminal("a", "server") }.isFailure)
    }

    @Test
    fun pushesSubPagesAndPopsBackToChat() {
        val nav = AppNavigator()
        nav.navigate(Route.Settings)
        nav.navigate(Route.Presets)
        assertEquals(listOf(Route.Chat, Route.Settings, Route.Presets), nav.backStack.toList())
        nav.back()
        assertEquals(Route.Settings, nav.current)
        nav.back()
        nav.back() // 栈底是聊天，再返回不变
        assertEquals(listOf(Route.Chat), nav.backStack.toList())
    }

    @Test
    fun navigatingToCurrentIsNoOpAndChatClearsStack() {
        val nav = AppNavigator()
        nav.navigate(Route.Environments)
        nav.navigate(Route.Environments)
        assertEquals(2, nav.backStack.size)
        nav.navigate(Route.Terminal(null, "server"))
        nav.navigate(Route.Chat)
        assertEquals(listOf(Route.Chat), nav.backStack.toList())
    }

    @Test
    fun backingOutOfEnvironmentKeepsDrawerButOpeningSearchHitResetsIt() {
        val nav = AppNavigator()
        val original = nav.chatReset
        nav.navigate(Route.Environments)
        nav.navigate(Route.Terminal(null, "server"))
        nav.back()
        nav.back()
        assertEquals(Route.Chat, nav.current)
        assertEquals(original, nav.chatReset)
        nav.navigate(Route.Search())
        nav.returnToChat()
        assertEquals(original + 1, nav.chatReset)
    }

    @Test
    fun returnToChatFromDeepStack() {
        val nav = AppNavigator()
        nav.navigate(Route.Search())
        nav.navigate(Route.Workspace("assistant", null))
        nav.returnToChat()
        assertEquals(Route.Chat, nav.current)
        assertEquals(1, nav.backStack.size)
    }

    @Test
    fun settingsHaveOneHomeAndDoNotMixConversationsWithWebSearch() {
        val pages = settingsSections.flatMap { section -> section.entries.map { it.destination } }
        assertEquals(pages.distinct(), pages)
        val expected = setOf(Route.Presets, Route.MemoryPersona, Route.ImageGeneration, Route.Speech,
            Route.DeliverResponse, Route.WebSearch, Route.BrowserSettings, Route.Skills, Route.Mcp, Route.Diagnostics,
            Route.Backup, Route.Appearance, Route.TaskAlerts, Route.SystemIntegration)
        assertEquals(expected, pages.toSet())
        fun group(route: Route) = settingsSections.single { it.entries.any { entry -> entry.destination == route } }.title
        assertEquals("多媒体", group(Route.ImageGeneration))
        assertEquals(group(Route.ImageGeneration), group(Route.Speech))
        assertEquals("工具与扩展", group(Route.DeliverResponse))
        assertEquals("工具与扩展", group(Route.WebSearch))
        assertEquals(group(Route.WebSearch), group(Route.BrowserSettings))
        assertEquals("应用", group(Route.TaskAlerts))
    }

    @Test
    fun openingRunReusesTaskCenterAndDoesNotReenterNotificationSettings() {
        val nav = AppNavigator()
        nav.navigate(Route.Tasks())
        nav.navigate(Route.TaskAlerts)
        nav.openTaskRun("run-1")
        assertEquals(listOf(Route.Chat, Route.Tasks("run-1")), nav.backStack.toList())
        nav.openTaskRun("run-1")
        nav.navigate(Route.TaskJournal("log"))
        nav.back()
        assertEquals(Route.Tasks("run-1"), nav.current)
        nav.navigate(Route.TaskJournal("log"))
        nav.openTaskRun("run-2")
        assertEquals(listOf(Route.Chat, Route.Tasks("run-2")), nav.backStack.toList())
        nav.back()
        assertEquals(Route.Chat, nav.current)
    }

    @Test
    fun openingRunFromAnotherPagePreservesItsBackDestination() {
        val nav = AppNavigator()
        nav.navigate(Route.Settings)
        nav.openTaskRun("run-1")
        assertEquals(Route.Tasks("run-1"), nav.current)
        nav.back()
        assertEquals(Route.Settings, nav.current)
    }

    @Test
    fun settingsAndChatShortcutsReturnToTheirOwnParent() {
        val nav = AppNavigator()
        nav.navigate(Route.Settings)
        settingsSections.flatMap { it.entries }.forEach { entry ->
            nav.navigate(entry.destination)
            nav.back()
            assertEquals(Route.Settings, nav.current)
        }
        nav.back()
        listOf(Route.Speech, Route.Skills, Route.Presets, Route.Workspace("assistant", null)).forEach { route ->
            nav.navigate(route)
            nav.back()
            assertEquals(Route.Chat, nav.current)
        }
        nav.navigate(Route.Environments)
        nav.navigate(Route.Workspace("assistant", null))
        nav.back()
        assertEquals(Route.Environments, nav.current)
        nav.back()
        assertEquals(Route.Chat, nav.current)
    }
}
