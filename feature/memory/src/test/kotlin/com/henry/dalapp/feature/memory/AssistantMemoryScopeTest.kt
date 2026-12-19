package com.henry.dalapp.feature.memory

import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.session.AssistantEditorScope
import com.henry.dalapp.session.selectedAssistant
import com.henry.dalapp.storage.ConversationSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantMemoryScopeTest {
    @Test fun aBlankDraftHistoryAndLaggingSelectionAreNotMemoryOwners() {
        val assistant = conversation("a", isAssistant = true)
        assertNull(selectedAssistant(null, assistant))
        assertNull(selectedAssistant("a", null))
        assertNull(selectedAssistant("b", assistant))
        assertNull(selectedAssistant("history", conversation("history", isAssistant = false)))
        assertSame(assistant, selectedAssistant("a", assistant))
    }

    @Test fun oldCallbacksCannotWriteOnSwitchOrAfterReturningToTheSameAssistant() {
        val firstVisit = AssistantEditorScope("a")
        val anotherAssistant = AssistantEditorScope("b")
        val returnVisit = AssistantEditorScope("a")
        assertTrue(firstVisit.isCurrent(firstVisit, "a"))
        // The intended callback owner, immediate selection and current editor must all still agree.
        assertFalse(firstVisit.isCurrent(firstVisit, "b"))
        assertFalse(firstVisit.isCurrent(firstVisit, null))
        assertFalse(firstVisit.isCurrent(anotherAssistant, "b"))
        assertFalse(firstVisit.isCurrent(returnVisit, "a"))
        assertTrue(returnVisit.isCurrent(returnVisit, "a"))
    }

    @Test fun reviewedPrivateDraftPreservesTheNewSharedValueUnlessItWasEdited() {
        val base = ResidentProfile(name = "A", identity = "Initial", user = "Old")
        val reviewed = base.copy(identity = "Updated", user = "New shared profile")
        val rename = ResidentProfileDraft(base, base.copy(name = "Renamed"))
        val userEdit = ResidentProfileDraft(base, base.copy(user = "Reviewed replacement"))
        assertEquals(reviewed.copy(name = "Renamed"), rename.replacement(reviewed))
        assertEquals(reviewed.copy(user = "Reviewed replacement"), userEdit.replacement(reviewed))
    }

    private fun conversation(id: String, isAssistant: Boolean) = ConversationSummary(
        id = id, title = "Same display name", presetId = null, reasoningLevel = ReasoningLevel.AUTO,
        approvalMode = ApprovalMode.ASK, workspacePath = "", pinned = false, createdAt = 0, updatedAt = 0,
        isAssistant = isAssistant,
    )
}
