package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.HostRun
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedApprovalRaceTest {
    @Test fun oldLongPollApprovalCannotOverwriteDirectRunningResponse() {
        val approval = "run-1" to "approval-1"
        val directResponse = HostRun("run-1", "RUNNING", approvalId = "")
        val oldLongPoll = HostRun("run-1", "APPROVAL", approvalId = "approval-1")

        var displayed = directResponse
        if (!isStaleApprovalSnapshot(approval, oldLongPoll)) displayed = oldLongPoll

        assertFalse(isStaleApprovalSnapshot(approval, directResponse))
        assertTrue(isStaleApprovalSnapshot(approval, oldLongPoll))
        assertTrue(displayed.status == "RUNNING")
    }

    @Test fun aLaterApprovalIsNotMistakenForThePreviousApproval() {
        val previous = "run-1" to "approval-1"
        assertFalse(isStaleApprovalSnapshot(previous, HostRun("run-1", "APPROVAL", approvalId = "approval-2")))
        assertFalse(isStaleApprovalSnapshot(previous, HostRun("run-2", "APPROVAL", approvalId = "approval-1")))
    }
}
