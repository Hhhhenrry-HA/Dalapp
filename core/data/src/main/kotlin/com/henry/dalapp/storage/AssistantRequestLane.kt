package com.henry.dalapp.storage

import com.henry.dalapp.host.HOST_COMPACT_ACTION
import com.henry.dalapp.host.HOST_CONTEXT_ACTION
import com.henry.dalapp.host.HOST_PRIVATE_MEMORY_READ
import com.henry.dalapp.host.HOST_PRIVATE_MEMORY_WRITE
import com.henry.dalapp.host.HOST_TRANSLATE_ACTION
import com.henry.dalapp.host.HOST_WORKSPACE_READ
import com.henry.dalapp.host.HOST_WORKSPACE_WRITE
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.storage.DalappConnectionPool.Lane

/** Approval is latency-sensitive control traffic and must bypass ordinary RPC serialization. */
internal fun assistantControlLane(action: String): Lane? = if (action == "approve") Lane.CONTROL else null

/** Only the chat subscription may occupy the long-poll lane. Never queue Stop behind a model translation. */
internal fun assistantRequestLane(action: String): Lane = when (action) {
    "chat" -> Lane.CHAT
    "download", "handoff", "tasks", "taskLog", "delegationRuns", "delegationLog", "groupRun",
    HOST_WORKSPACE_READ, HOST_PRIVATE_MEMORY_READ, HOST_TRANSLATE_ACTION, HOST_CONTEXT_ACTION,
    HostHistoryActions.SEARCH, HostHistoryActions.LOCATE, HostHistoryActions.DELETE_RECEIPT, HostHistoryActions.VERSIONS, HostHistoryActions.VERSION -> Lane.DOWNLOAD
    "create", "update", "delete", "send", "approve", "stop", "run", "schedule", "pauseTask", "resumeTask",
    "deleteTask", "cancelContinuations", "groupSend", "groupDelete", "upload", HOST_WORKSPACE_WRITE,
    HOST_PRIVATE_MEMORY_WRITE, HOST_COMPACT_ACTION, HostHistoryActions.DELETE, HostHistoryActions.RESUBMIT,
    HostHistoryActions.REGENERATE -> Lane.RPC
    else -> throw IllegalArgumentException("Not an assistant request")
}
