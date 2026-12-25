package com.henry.dalapp.storage

import com.henry.dalapp.host.*
import com.henry.dalapp.storage.DalappConnectionPool.Lane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AssistantRequestLaneTest {
    @Test fun approvalUsesUrgentControlLane() {
        assertEquals(Lane.CONTROL, assistantRequestLane("approve"))
        assertEquals(Lane.RPC, assistantRequestLane("send"))
        assertEquals(Lane.RPC, assistantRequestLane("stop"))
    }

    @Test fun pairedAssistantActionsDoNotCompeteWithChatSubscription() {
        assertEquals(Lane.CHAT, assistantRequestLane("chat"))
        for (request in listOf(HostHistoryActions.SEARCH, HostHistoryActions.LOCATE, HostHistoryActions.VERSIONS,
            HostHistoryActions.VERSION, HOST_CONTEXT_ACTION, HOST_TRANSLATE_ACTION, HOST_WORKSPACE_READ, HOST_PRIVATE_MEMORY_READ)) {
            assertEquals(Lane.DOWNLOAD, assistantRequestLane(request))
        }
        for (request in listOf(HostHistoryActions.CONTINUE, HostHistoryActions.RESUBMIT, HostHistoryActions.DELETE, HostHistoryActions.CLEAR, HostHistoryActions.REGENERATE,
            HOST_COMPACT_ACTION, HOST_WORKSPACE_WRITE, HOST_PRIVATE_MEMORY_WRITE, HOST_GROUP_ATTACHMENT, "stop", "upload")) {
            assertEquals(Lane.RPC, assistantRequestLane(request))
        }
        assertThrows(IllegalArgumentException::class.java) { assistantRequestLane("sync") }
    }
}
