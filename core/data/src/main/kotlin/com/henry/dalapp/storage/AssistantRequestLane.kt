package com.henry.dalapp.storage

import com.henry.dalapp.host.HOST_COMPACT_ACTION
import com.henry.dalapp.host.HOST_CONTEXT_ACTION
import com.henry.dalapp.host.HOST_PRIVATE_MEMORY_READ
import com.henry.dalapp.host.HOST_PRIVATE_MEMORY_WRITE
import com.henry.dalapp.host.HOST_TRANSLATE_ACTION
import com.henry.dalapp.host.HOST_WORKSPACE_READ
import com.henry.dalapp.host.HOST_WORKSPACE_WRITE
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.host.HostPortraitActions
import com.henry.dalapp.storage.DalappConnectionPool.Lane

/** Only the chat subscription may occupy the long-poll lane. Never queue Stop behind a model translation. */
internal fun assistantRequestLane(action: String): Lane = when (action) {
    "chat" -> Lane.CHAT
    "approve" -> Lane.CONTROL
    "download", "handoff", "tasks", "taskLog", "delegationRuns", "delegationLog", "groupRun",
    com.henry.dalapp.host.HOST_GROUP_CONTEXT, com.henry.dalapp.host.HOST_COMMAND_TAIL,
    HOST_WORKSPACE_READ, HOST_PRIVATE_MEMORY_READ, HOST_TRANSLATE_ACTION, HOST_CONTEXT_ACTION, HostPortraitActions.READ,
    HostHistoryActions.SEARCH, HostHistoryActions.LOCATE, HostHistoryActions.DELETE_RECEIPT, HostHistoryActions.VERSIONS, HostHistoryActions.VERSION -> Lane.DOWNLOAD
    "create", "update", com.henry.dalapp.host.HOST_SELECT_MODEL, "delete", "send", "stop", "run", "schedule", "pauseTask", "resumeTask",
    com.henry.dalapp.host.HOST_GROUP_REPLICA_BEGIN, com.henry.dalapp.host.HOST_GROUP_REPLICA_PAGE,
    com.henry.dalapp.host.HOST_GROUP_REPLICA_COMMIT, com.henry.dalapp.host.HOST_GROUP_COMPACT,
    com.henry.dalapp.host.HOST_GROUP_ATTACHMENT,
    "deleteTask", com.henry.dalapp.host.RUN_TASK_NOW, "cancelContinuations", "groupSend", "groupDelete", "upload", HOST_WORKSPACE_WRITE,
    HOST_PRIVATE_MEMORY_WRITE, HOST_COMPACT_ACTION, HostHistoryActions.DELETE, HostHistoryActions.CLEAR, HostHistoryActions.RESUBMIT,
    HostPortraitActions.STAGE, HostPortraitActions.DISCARD, HostPortraitActions.SAVE,
    HostHistoryActions.REGENERATE, HostHistoryActions.CONTINUE -> Lane.RPC
    else -> throw IllegalArgumentException("Not an assistant request")
}
