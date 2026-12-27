package com.henry.dalapp.host

enum class HostedResolution {
    ACCEPTED,
    /** The outcome was checked but acceptance was not established. This does not authorize a retry. */
    CHECKED_MISSING,
    UNKNOWN,
}

private val terminalStatuses = setOf("SUCCEEDED", "FAILED", "STOPPED", "INTERRUPTED")

val HostRun.isTerminalHostedRun: Boolean get() = status in terminalStatuses

/**
 * Reconcile without sending another write. Use a verified assistant tail read after the exact lookup;
 * [missing] means that lookup explicitly returned NOT_FOUND, not that the connection failed.
 * Positive history-deletion receipts and an absent assistant require separate proof from the caller.
 */
fun reconcileHostedAction(request: HostRequest, assistant: HostAssistant, exact: HostRun?, missing: Boolean): HostedResolution {
    val receipt = exact?.takeIf { it.id == request.runId }
    val current = assistant.active?.takeIf { it.id == request.runId }
    val checkedMissing = if (missing) HostedResolution.CHECKED_MISSING else HostedResolution.UNKNOWN
    val checkedRun = if (receipt != null) HostedResolution.CHECKED_MISSING else checkedMissing
    return when (request.action) {
        "send", HOST_COMPACT_ACTION, HostHistoryActions.CONTINUE, HostHistoryActions.RESUBMIT, HostHistoryActions.REGENERATE ->
            if (receipt != null || current != null) HostedResolution.ACCEPTED else checkedMissing
        "approve" -> if (current == null || current.status != "APPROVAL" || current.approvalId != request.approvalId)
            HostedResolution.ACCEPTED else checkedRun
        "stop" -> if (current == null || receipt?.isTerminalHostedRun == true) HostedResolution.ACCEPTED else checkedRun
        "cancelContinuations" -> if (assistant.pendingContinuations == 0) HostedResolution.ACCEPTED else HostedResolution.CHECKED_MISSING
        HOST_SELECT_MODEL -> if (assistant.id == request.assistantId && assistant.revision == request.revision &&
            assistant.modelId == request.modelId) HostedResolution.ACCEPTED else HostedResolution.CHECKED_MISSING
        "update" -> if (assistant.matchesHostedUpdate(request)) HostedResolution.ACCEPTED else HostedResolution.CHECKED_MISSING
        HostHistoryActions.DELETE, HostHistoryActions.CLEAR, HostHistoryActions.DELETE_RECEIPT -> checkedMissing
        "delete" -> HostedResolution.CHECKED_MISSING // Only NOT_FOUND on chat confirms deletion.
        else -> HostedResolution.UNKNOWN
    }
}

private fun HostAssistant.matchesHostedUpdate(request: HostRequest): Boolean =
    revision == request.revision && name == request.name && identity == request.identity && soul == request.soul &&
        modelId == request.modelId && mode == request.mode && reasoningLevel == request.reasoningLevel
