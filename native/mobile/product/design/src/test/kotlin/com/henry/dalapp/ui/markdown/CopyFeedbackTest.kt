package com.henry.dalapp.ui.markdown

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CopyFeedbackTest {
    @Test fun repeatClickWritesAgainAndRestartsFeedback() = runTest {
        val state = CopyFeedbackState(this)
        var writes = 0
        state.copy { writes++ }
        advanceTimeBy(1_499)
        assertTrue(state.copied)
        state.copy { writes++ }
        assertEquals(2, writes)
        advanceTimeBy(1_499)
        assertTrue(state.copied)
        advanceTimeBy(1)
        runCurrent()
        assertFalse(state.copied)
    }
}
