package com.henry.dalapp.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageNavigationTest {
    private val saved = ReadingPosition("old", 0, 0, false, ReplyMarker("old", 42))

    @Test fun openingFromDrawerOverridesEvenAnOldFirstMessageMark() {
        assertNull(readingAnchor(saved, true, 0))
        assertNull(readingAnchor(saved.copy(index = 5000), true, 5000))
    }

    @Test fun previouslyAtBottomStaysAtBottomWhenNewMessagesArrive() {
        assertNull(readingAnchor(saved.copy(atEnd = true), false, 0))
    }

    @Test fun missingAnchorDoesNotFallBackToAnUnrelatedIndex() {
        assertNull(readingAnchor(saved, false, -1))
        assertNull(readingAnchor(null, false, -1))
    }

    @Test fun returningFromSettingsPreservesDeliberateReadingPosition() {
        assertEquals(37, readingAnchor(saved, false, 37))
    }
}
