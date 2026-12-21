package com.henry.dalapp.integration

import com.henry.dalapp.feature.chat.QUICK_REPLY_TEXT_LIMIT
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickAssistantAdmissionTest {
    @Test fun oversizedInputRoutesToTheFullChatInsteadOfAttemptingDirectSend() {
        val largestQuickReply = "字".repeat(QUICK_REPLY_TEXT_LIMIT)
        assertTrue(quickPanelSendsDirectly(canSend = true, text = largestQuickReply))
        assertFalse(quickPanelSendsDirectly(canSend = true, text = "$largestQuickReply!"))
        assertFalse(quickPanelSendsDirectly(canSend = false, text = "short"))
    }
}
