package com.henry.dalapp.feature.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageNavigationTest {
    @Test fun lastItemVisibilityAloneDoesNotMeanAtBottom() {
        assertTrue(showReturnToBottom(true, null, 80))
        assertTrue(showReturnToBottom(true, 9000, 80))
        assertTrue(showReturnToBottom(true, 81, 80))
    }

    @Test fun trailingMarginOrEndOfListHidesTheButton() {
        assertFalse(showReturnToBottom(true, 80, 80))
        assertFalse(showReturnToBottom(true, 1, 80))
        assertFalse(showReturnToBottom(false, 0, 80))
        assertFalse(showReturnToBottom(false, null, 80))
    }
}
