package com.henry.dalapp.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

/** 返回栈规则与改版前的 enum 导航保持一致。 */
class AppNavigatorTest {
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
        nav.navigate(Route.Terminal)
        nav.navigate(Route.Chat)
        assertEquals(listOf(Route.Chat), nav.backStack.toList())
    }

    @Test
    fun returnToChatFromDeepStack() {
        val nav = AppNavigator()
        nav.navigate(Route.Search)
        nav.navigate(Route.Workspace)
        nav.returnToChat()
        assertEquals(Route.Chat, nav.current)
        assertEquals(1, nav.backStack.size)
    }
}
