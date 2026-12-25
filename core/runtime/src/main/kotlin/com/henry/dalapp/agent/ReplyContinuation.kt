package com.henry.dalapp.agent

/** A replacement can reuse the summary before the question, never one summarizing the old answer. */
fun Iterable<AgentMessage>.rewindMarker(): AgentMessage? {
    val prefix = lastOrNull { it.compaction?.turnStart != null }?.compaction?.turnStart ?: return null
    return AgentMessage(role = MessageRole.CHECKPOINT, content = prefix.content,
        compaction = CompactionRecord(0, 0, prefix.archivedThrough, turnStart = prefix, restored = true))
}

fun AgentMessage.hasRepeatRisk(): Boolean =
    requiresReview || toolCalls.isNotEmpty() && !DeliverResponseProtocol.isPreludeCall(this)

/** A checkpoint or a routine stop alone is not an old answer. */
fun Iterable<AgentMessage>.containsArchivedWork(): Boolean = any {
    it.role == MessageRole.ASSISTANT || it.role == MessageRole.TOOL || it.requiresReview
}

fun Iterable<AgentMessage>.containsInterruptedAttempt(): Boolean = any {
    it.role != MessageRole.CHECKPOINT || it.compaction?.error != null
}

/** A continuation is derived under the owner's history lock, never from a client-supplied transcript. */
class ReplyContinuation internal constructor(
    val history: List<AgentMessage>,
    /** Removed atomically with the failure notice, never sent to the model. */
    val discardedDraft: AgentMessage?,
    val recovery: ReplyRecovery,
) {
    val question: AgentMessage get() = history.last { it.role == MessageRole.USER }
}

/** Validate the whole current batch chain, not just the last receipt (providers may recycle call ids).
 * A deleted receipt, new question, delegation or unknown outcome must invalidate the cut. */
fun List<AgentMessage>.replyContinuation(): ReplyContinuation? {
    val marker = lastOrNull()?.takeIf { it.role == MessageRole.NOTICE && it.isError && !it.requiresReview && !it.isDelegationEvent }
    val recovery = marker?.recovery ?: return null
    val previous = getOrNull(lastIndex - 1)
    val draft = previous?.takeIf {
        it.role == MessageRole.ASSISTANT && !it.isStreaming && !it.isError && !it.requiresReview &&
            it.toolCalls.isEmpty() && it.attachments.isEmpty() && it.expression == null &&
            (it.content.isBlank() && it.thoughts.isNotEmpty() || recovery.hasPrefix && it.content.isNotBlank())
    }
    if (recovery.hasPrefix && draft == null) return null
    val history = subList(0, if (draft == null) lastIndex else lastIndex - 1)
    if (history.settledReceiptCount() != recovery.receipts) return null
    return ReplyContinuation(history.toList(), draft, recovery.copy(hasPrefix = false))
}

/** The same boundary must be valid at failure and at admission, including before the first tool. */
private fun List<AgentMessage>.settledReceiptCount(): Int? {
    val start = indexOfLast { it.startsModelTurn }
    if (start < 0 || this[start].role != MessageRole.USER || this[start].delegationSource != null ||
        this[start].isGroupInput || this[start].isDelegationEvent) return null
    val suffix = subList(start + 1, size)
    val paired = ToolReceipts(suffix)
    var receipts = 0
    for (row in suffix) {
        if (row.isStreaming || row.isDelegationEvent || row.requiresReview || row.delegationSource != null) return null
        when (row.role) {
            MessageRole.ASSISTANT -> {
                if (row.toolCalls.isEmpty()) return null
                if (paired[row.id].size != row.toolCalls.size) return null
                for (call in row.toolCalls) {
                    val result = paired[row.id][call.id] ?: return null
                    if (result.toolName != call.name || !result.settledForReply()) return null
                }
            }
            MessageRole.TOOL -> {
                if (!paired.isAttached(row)) return null
                receipts++
            }
            MessageRole.CHECKPOINT -> if (row.compaction == null || row.compaction?.error != null) return null
            MessageRole.NOTICE, MessageRole.USER -> return null
        }
    }
    return receipts
}

private fun AgentMessage.settledForReply(): Boolean {
    if (toolName == DELEGATE_TASK_TOOL) return false
    return when (toolStatus) {
        ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.FAILED, ToolOutcomeStatus.SKIPPED -> true
        else -> false
    }
}

/** Capture only at the model I/O boundary. Working contains no correction prompt or draft. */
internal fun List<AgentMessage>.interruptedModelStep(hasDraft: Boolean): ReplyRecovery? =
    settledReceiptCount()?.let { ReplyRecovery(it, hasPrefix = hasDraft) }
