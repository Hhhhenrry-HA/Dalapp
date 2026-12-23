package com.henry.dalapp.feature.memory

import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.session.selectedAssistant
import com.henry.dalapp.storage.AssistantPersona
import com.henry.dalapp.storage.ConversationSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class AssistantMemoryScopeTest {
    @Test fun activeSelectionRejectsDraftHistoryAndMismatchedChat() {
        val assistant = ConversationSummary(id = "a", title = "Same display name", presetId = null,
            reasoningLevel = ReasoningLevel.AUTO, approvalMode = ApprovalMode.ASK, createdAt = 0, updatedAt = 0,
            isAssistant = true)
        assertNull(selectedAssistant(null, assistant))
        assertNull(selectedAssistant("a", null))
        assertNull(selectedAssistant("b", assistant))
        assertNull(selectedAssistant("a", assistant.copy(isAssistant = false)))
        assertSame(assistant, selectedAssistant("a", assistant))
    }
    @Test fun reviewedPersonaDraftReplacesOnlyTheFieldsTheUserEdited() {
        val base = AssistantPersona(name = "A", identity = "Initial identity", soul = "Initial style")
        val reviewed = base.copy(identity = "New identity", soul = "New style")
        val rename = ProfileDraft(base, base.copy(name = " Renamed "))
        val style = ProfileDraft(base, base.copy(soul = "Reviewed replacement"))
        assertEquals(reviewed.copy(name = "Renamed"), rename.replacement(reviewed))
        assertEquals(reviewed.copy(soul = "Reviewed replacement"), style.replacement(reviewed))
    }
}
