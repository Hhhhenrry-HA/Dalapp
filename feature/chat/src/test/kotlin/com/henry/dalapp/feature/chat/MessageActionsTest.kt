package com.henry.dalapp.feature.chat

import androidx.compose.ui.text.input.TextFieldValue
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyRecovery
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.host.isChatIssue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageActionsTest {
    private val question = AgentMessage(role = MessageRole.USER, id = "q", content = "a")
    private val actions = MessageActions("chat").apply {
        questionId = question.id
        expectedTail = "tail"
        canChange = true
        recovery = ReplyRecovery(3)
        leaveFocus = {}
    }

    @Test fun editKeepsItsTextUntilAcceptanceAndUnchangedTextMeansRepeat() {
        val edits = mutableListOf<String?>()
        var accept: (() -> Unit)? = null
        actions.onRepeat = { _, _, edit, _, accepted -> edits.add(edit); accept = accepted }
        actions.toggle(question.id)
        actions.edit(question)
        actions.repeat()
        assertEquals(listOf<String?>(null), edits)
        assertNotNull(actions.editing)
        actions.editing?.value = TextFieldValue("b")
        actions.repeat()
        assertEquals(listOf(null, "b"), edits)
        assertEquals(question.id, actions.expandedId)
        checkNotNull(accept).invoke()
        assertNull(actions.expandedId)
        assertNull(actions.editing)
    }

    @Test fun toolRiskOnlyBlocksRestartAndConfirmationCannotMoveToANewerTail() {
        val calls = mutableListOf<Boolean>()
        actions.onRepeat = { _, _, _, resume, _ -> calls.add(resume) }
        val tool = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(ToolCall("call", "write", "{}")))
        assertFalse(listOf(tool, question).hasRepeatRisk(question.id))
        actions.hasToolActivity = listOf(question, tool).hasRepeatRisk(question.id)
        actions.repeat(resume = true)
        actions.repeat()
        assertTrue(actions.confirmRepeat)
        actions.expectedTail = "new"
        actions.repeat(confirmed = true)
        assertEquals(listOf(true), calls)
        actions.dismissDialog()
        actions.repeat()
        actions.repeat(confirmed = true)
        assertEquals(listOf(true, false), calls)
    }

    @Test fun theFailureBarOffersRecoveryOnlyForTheVerifiedModelFailure() {
        val dismissals = ChatIssueDismissals(startedAt = 100)
        val failure = AgentMessage(id = "failed", role = MessageRole.NOTICE, isError = true, createdAt = 101,
            recovery = ReplyRecovery(receipts = 3, hasPrefix = false))
        fun select(issue: AgentMessage = failure, error: String? = null, recoveryId: String? = failure.id) =
            dismissals.select(actions.owner, issue, error, recoveryId, fresh = true)

        assertEquals(R.string.message_resume, select()?.recoveryLabel)
        assertEquals(R.string.message_retry_step, select(failure.copy(recovery = ReplyRecovery(0, false)))?.recoveryLabel)
        assertNull(select(recoveryId = "elsewhere")?.recoveryLabel)
        assertNull(select(recoveryId = null)?.recoveryLabel)
        assertNull(select(failure.copy(isError = false))) // A deliberate stop is quiet.
        val connection = checkNotNull(select(error = "offline"))
        assertEquals("offline", connection.error)
        assertNull(connection.recoveryLabel)
        val review = failure.copy(requiresReview = true, recovery = null)
        val visible = checkNotNull(select(review, error = "offline"))
        assertEquals(review, visible.issue)
        assertNull(visible.error)
        assertNull(visible.recoveryLabel)

        actions.toggle(question.id)
        dismissals.dismiss(actions.owner, failure)
        assertNull(select())
        assertEquals(question.id, actions.expandedId)
        assertTrue(actions.canResume)
    }

    @Test fun dismissedFailuresDoNotFollowTheReaderToAnotherConversationOrHideANewFailure() {
        val dismissals = ChatIssueDismissals(startedAt = 100)
        val failure = AgentMessage(role = MessageRole.NOTICE, isError = true, createdAt = 101)
        assertTrue(failure.isChatIssue())
        assertFalse(failure.copy(isError = false).isChatIssue())
        assertFalse(dismissals.visible("a", failure.copy(createdAt = 99)))
        assertTrue(dismissals.visible("a", failure))
        assertFalse(dismissals.visible("a", failure, fresh = false))
        assertTrue(dismissals.visible("a", failure.copy(createdAt = 99), fresh = true))
        assertTrue(dismissals.visible("a", failure.copy(createdAt = 99, requiresReview = true), fresh = false))
        dismissals.dismiss("a", failure)
        assertFalse(dismissals.visible("a", failure, fresh = true))
        assertTrue(dismissals.visible("b", failure, fresh = true))
        assertTrue(dismissals.visible("a", failure.copy(id = "new"), fresh = true))
    }
}
