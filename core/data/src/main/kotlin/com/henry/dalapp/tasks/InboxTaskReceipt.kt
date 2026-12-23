package com.henry.dalapp.tasks

/** Read-only projection of a phone task occurrence, not a chat message or a notification receipt. */
data class InboxTaskReceipt(
    val runId: String,
    val taskId: String,
    val title: String,
    val status: RunStatus,
    /** Older runs may not have recorded a kind. Never infer it from the editable plan. */
    val kind: TaskKind?,
    val detail: String,
    val finishedAt: Long,
    val journalId: String?,
    /** Live local assistant destination, null for ownerless and retired destinations. */
    val assistantId: String?,
    /** Original owner when recorded or recoverable from the occurrence's existing journal. */
    val originatingAssistantId: String?,
) {
    val isReminder: Boolean get() = kind == TaskKind.REMINDER && status == RunStatus.SUCCEEDED
}
