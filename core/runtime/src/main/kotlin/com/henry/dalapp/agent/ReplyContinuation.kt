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
    val prefix: AgentMessage?,
    val recovery: ReplyRecovery,
) {
    val question: AgentMessage get() = history.last { it.role == MessageRole.USER }
}

/** Validate the whole current batch chain, not just the last receipt (providers may recycle call ids).
 * A deleted receipt, new question, delegation or unknown outcome must invalidate the cut. */
fun List<AgentMessage>.replyContinuation(): ReplyContinuation? {
    val marker = lastOrNull()?.takeIf { it.role == MessageRole.NOTICE && !it.requiresReview && !it.isDelegationEvent }
    val recovery = marker?.recovery ?: return null
    val start = indexOfLast { it.role == MessageRole.USER }
    if (start < 0 || this[start].delegationSource != null || this[start].isGroupInput || this[start].isDelegationEvent) return null
    val prefix = if (recovery.hasPrefix) {
        getOrNull(lastIndex - 1)?.takeIf { it.role == MessageRole.ASSISTANT && !it.isStreaming &&
            !it.isError && it.content.isNotBlank() && it.toolCalls.isEmpty() && it.attachments.isEmpty() && it.expression == null }
            ?: return null
    } else null
    val end = if (prefix == null) lastIndex else lastIndex - 1
    if (start >= end) return null
    val suffix = subList(start + 1, end)
    val paired = ToolReceipts(suffix)
    var receipts = 0
    var progress = prefix != null
    for (row in suffix) {
        if (row.isStreaming || row.isDelegationEvent || row.requiresReview || row.delegationSource != null) return null
        when (row.role) {
            MessageRole.ASSISTANT -> {
                if (row.toolCalls.isEmpty()) {
                    if (row !== suffix.last() || row.content.isNotBlank() || row.thoughts.isEmpty() || row.attachments.isNotEmpty()) return null
                    continue
                }
                if (paired[row.id].size != row.toolCalls.size) return null
                for (call in row.toolCalls) {
                    val result = paired[row.id][call.id] ?: return null
                    if (result.toolName != call.name || !result.settledForReply()) return null
                }
                if (!DeliverResponseProtocol.isPreludeCall(row)) progress = true
            }
            MessageRole.TOOL -> {
                if (!paired.isAttached(row)) return null
                receipts++
            }
            MessageRole.CHECKPOINT -> if (row.compaction == null || row.compaction?.error != null) return null
            MessageRole.NOTICE, MessageRole.USER -> return null
        }
    }
    if (!progress || receipts != recovery.receipts) return null
    return ReplyContinuation(take(end), prefix, recovery)
}

private fun AgentMessage.settledForReply(): Boolean {
    if (toolName == DELEGATE_TASK_TOOL) return false
    return when (toolStatus) {
        ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.FAILED, ToolOutcomeStatus.SKIPPED -> true
        else -> false
    }
}

/** Capture only at the model I/O boundary. Working contains no correction prompt or draft. */
internal fun List<AgentMessage>.interruptedModelStep(hasPrefix: Boolean): ReplyRecovery? {
    val start = indexOfLast { it.startsModelTurn }
    if (start < 0 || this[start].role != MessageRole.USER || this[start].delegationSource != null) return null
    val suffix = subList(start + 1, size)
    if (!hasPrefix && suffix.none { it.role == MessageRole.ASSISTANT && !DeliverResponseProtocol.isPreludeCall(it) }) return null
    if (suffix.any { it.isDelegationEvent || it.role == MessageRole.TOOL && !it.settledForReply() }) return null
    return ReplyRecovery(suffix.count { it.role == MessageRole.TOOL }, hasPrefix)
}
