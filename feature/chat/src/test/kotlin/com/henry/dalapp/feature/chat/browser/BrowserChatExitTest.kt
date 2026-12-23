package com.henry.dalapp.feature.chat.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserChatExitTest {
    @Test fun ordinaryNavigationLeavesImmediatelyWhenThereAreNoPages() {
        val exit = BrowserChatExit { false }
        var navigationCount = 0
        exit.request { navigationCount++ }
        assertNull(exit.pending)
        assertEquals(1, navigationCount)
    }

    @Test fun confirmedNavigationExecutesOnlyTheActionShownByTheDialog() {
        val exit = BrowserChatExit { true }
        val destinations = mutableListOf<String>()
        exit.request { destinations.add("chat details") }
        val request = checkNotNull(exit.pending)
        exit.request { destinations.add("messages") }
        assertEquals(emptyList<String>(), destinations)
        exit.confirm(request)
        exit.confirm(request)
        assertEquals(listOf("chat details"), destinations)
    }

    @Test fun aCancelledHandoffCanBeRetriedWithoutCommittingOrConsumingTheNextRequest() {
        val exit = BrowserChatExit { true }
        var cancelled = 0
        var committed = 0
        exit.request({ cancelled++ }) { committed++ }
        val pending = checkNotNull(exit.pending)
        exit.dismiss(pending)
        exit.dismiss(pending)
        exit.confirm(pending)
        assertEquals(1, cancelled)
        assertEquals(0, committed)
        exit.request({ cancelled++ }) { committed++ }
        exit.confirm(checkNotNull(exit.pending))
        assertEquals(1, committed)
        assertEquals(1, cancelled)
    }

    @Test fun dismissedOrDisposedConfirmationCannotNavigate() {
        var hasPages = true
        val exit = BrowserChatExit { hasPages }
        val destinations = mutableListOf<String>()
        exit.request { destinations.add("first") }
        val dismissed = checkNotNull(exit.pending)
        exit.dismiss(dismissed)
        var cancelled = 0
        exit.request({ cancelled++ }) { destinations.add("second") }
        val disposed = checkNotNull(exit.pending)
        exit.confirm(dismissed)
        exit.dismiss(dismissed)
        assertEquals(disposed, exit.pending)
        exit.dispose()
        exit.confirm(disposed)
        assertEquals(1, cancelled)
        hasPages = false
        exit.request { destinations.add("third") }
        assertNull(exit.pending)
        assertEquals(emptyList<String>(), destinations)
    }
}
