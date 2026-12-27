package com.henry.dalapp.host

import com.henry.dalapp.host.HostedResolution.ACCEPTED
import com.henry.dalapp.host.HostedResolution.CHECKED_MISSING
import com.henry.dalapp.host.HostedResolution.UNKNOWN
import org.junit.Assert.assertEquals
import org.junit.Test

class HostedActionReconciliationTest {
    private val assistant = HostAssistant("assistant", "Assistant", "model")
    private val run = HostRun("run", "RUNNING")
    private val otherRun = HostRun("other", "RUNNING")
    private fun request(action: String) = HostRequest(action, assistantId = assistant.id, runId = run.id)

    @Test fun runAdmissionNeedsTheOriginalRunAndSeparatesAbsenceFromLookupFailure() {
        for (action in listOf("send", HOST_COMPACT_ACTION, HostHistoryActions.REGENERATE, HostHistoryActions.RESUBMIT, HostHistoryActions.CONTINUE)) {
            val send = request(action)
            val busy = assistant.copy(active = otherRun)
            assertEquals(UNKNOWN, reconcileHostedAction(send, busy, null, missing = false))
            assertEquals(UNKNOWN, reconcileHostedAction(send, busy, otherRun, missing = false))
            assertEquals(CHECKED_MISSING, reconcileHostedAction(send, busy, null, missing = true))
            assertEquals(ACCEPTED, reconcileHostedAction(send, busy, run.copy(status = "FAILED"), missing = false))
            assertEquals(ACCEPTED, reconcileHostedAction(send, assistant.copy(active = run), null, missing = true))
        }
    }

    @Test fun onlyTheOriginalStillWaitingApprovalRemainsPending() {
        val approval = request("approve").copy(approvalId = "approval")
        val waiting = run.copy(status = "APPROVAL", approvalId = approval.approvalId)
        val unchanged = assistant.copy(active = waiting)
        assertEquals(UNKNOWN, reconcileHostedAction(approval, unchanged, null, missing = false))
        assertEquals(CHECKED_MISSING, reconcileHostedAction(approval, unchanged, waiting, missing = false))
        assertEquals(CHECKED_MISSING, reconcileHostedAction(approval, unchanged, null, missing = true))
        assertEquals(ACCEPTED, reconcileHostedAction(approval, assistant.copy(active = waiting.copy(approvalId = "next")), null, missing = false))
        assertEquals(ACCEPTED, reconcileHostedAction(approval, assistant.copy(active = run), null, missing = false))
        assertEquals(ACCEPTED, reconcileHostedAction(approval, assistant, null, missing = false))
    }

    @Test fun stopWaitsForTheOriginalRunToLeaveOrHaveATerminalReceipt() {
        val stop = request("stop")
        val busy = assistant.copy(active = run)
        assertEquals(UNKNOWN, reconcileHostedAction(stop, busy, null, missing = false))
        assertEquals(UNKNOWN, reconcileHostedAction(stop, busy, otherRun.copy(status = "STOPPED"), missing = false))
        assertEquals(CHECKED_MISSING, reconcileHostedAction(stop, busy, run, missing = false))
        assertEquals(CHECKED_MISSING, reconcileHostedAction(stop, busy, null, missing = true))
        for (status in listOf("SUCCEEDED", "FAILED", "STOPPED", "INTERRUPTED")) {
            assertEquals(ACCEPTED, reconcileHostedAction(stop, busy, run.copy(status = status), missing = false))
        }
        assertEquals(ACCEPTED, reconcileHostedAction(stop, assistant.copy(active = otherRun), null, missing = false))
    }

    @Test fun modelSelectionRequiresTheSameFriendRevisionAndModelAfterALostReceipt() {
        val select = assistant.selectModelRequest("other", HostModelGrant("service", 4))
        val saved = assistant.copy(modelId = select.modelId, revision = select.revision)
        assertEquals(ACCEPTED, reconcileHostedAction(select, saved, null, missing = false))
        for (other in listOf(saved.copy(id = "different"), saved.copy(modelId = assistant.modelId),
            saved.copy(revision = assistant.revision), saved.copy(revision = saved.revision + 1))) {
            assertEquals(CHECKED_MISSING, reconcileHostedAction(select, other, null, missing = false))
        }
    }

    @Test fun snapshotOnlyActionsConfirmExactStateButNeverInferDeletion() {
        val update = request("update").copy(name = assistant.name, modelId = assistant.modelId, revision = assistant.revision + 1)
        val updated = assistant.copy(revision = update.revision)
        assertEquals(CHECKED_MISSING, reconcileHostedAction(update, assistant, null, missing = false))
        assertEquals(CHECKED_MISSING, reconcileHostedAction(update, updated.copy(name = "Another name"), null, missing = false))
        assertEquals(ACCEPTED, reconcileHostedAction(update, updated, null, missing = false))
        assertEquals(ACCEPTED, reconcileHostedAction(request("cancelContinuations"), assistant, null, missing = false))
        assertEquals(CHECKED_MISSING, reconcileHostedAction(request("cancelContinuations"), assistant.copy(pendingContinuations = 1), null, missing = false))
        assertEquals(CHECKED_MISSING, reconcileHostedAction(request("delete"), assistant, null, missing = false))
        for (action in listOf(HostHistoryActions.CLEAR, HostHistoryActions.DELETE, HostHistoryActions.DELETE_RECEIPT)) {
            assertEquals(UNKNOWN, reconcileHostedAction(request(action), assistant, run, missing = false))
            assertEquals(CHECKED_MISSING, reconcileHostedAction(request(action), assistant, null, missing = true))
        }
    }
}
