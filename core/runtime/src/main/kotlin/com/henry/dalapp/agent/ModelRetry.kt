package com.henry.dalapp.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject

private const val MAX_RETRIES = 3
const val MODEL_RETRY_MAX_WAIT_MS = 30_000L

/** Receipts can address either ID. The two aliases of one call must not name a sibling. */
private fun List<ToolCall>.hasAmbiguousIds(): Boolean {
    if (isEmpty()) return false
    val seen = hashSetOf<String>()
    return any { call ->
        val wire = call.wireId()
        call.id.isBlank() || !seen.add(call.id) || (wire != call.id && !seen.add(wire))
    }
}

private fun LlmChatResult.issue(requireDelivery: Boolean): ReplyIssue? = when {
    completionState != CompletionState.COMPLETE && (toolCalls.isNotEmpty() ||
        finishReason == "MALFORMED_FUNCTION_CALL" || finishReason == "UNEXPECTED_TOOL_CALL") -> ReplyIssue.TOOL_ARGUMENTS
    completionState == CompletionState.TRUNCATED -> ReplyIssue.TRUNCATED
    completionState != CompletionState.COMPLETE -> ReplyIssue.INCOMPLETE
    toolCalls.hasAmbiguousIds() || toolCalls.any { call ->
        call.name.isBlank() || try {
            AgentJson.parseToJsonElement(call.argumentsJson.ifBlank { "{}" }) !is JsonObject
        } catch (_: IllegalArgumentException) { true }
    } -> ReplyIssue.TOOL_ARGUMENTS
    requireDelivery && toolCalls.isEmpty() && text.isNotBlank() -> ReplyIssue.DELIVERY_REQUIRED
    toolCalls.isNotEmpty() || text.isNotBlank() -> null
    thoughts.isNotEmpty() -> ReplyIssue.THOUGHT_ONLY
    else -> ReplyIssue.EMPTY
}

/** Format correction is separate from transport retry. A stream draft is never model input. */
private fun LlmChatRequest.correct(issue: ReplyIssue): LlmChatRequest {
    val instruction = when {
        issue == ReplyIssue.TOOL_ARGUMENTS -> "上一批工具调用格式不完整，整批均未执行。请重新生成完整的工具调用，参数必须是 JSON 对象。"
        tools.any { it.name == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL } -> DeliverResponseProtocol.DELIVERY_FINAL_STEP
        else -> "上条回复没有完整结果。请继续未完成的工作，完成后给出正文。"
    }
    return copy(messages = messages + AgentMessage(role = MessageRole.USER,
        content = "$instruction 已有工具回执的操作不要重复执行。"))
}

/** Retry only the request at this step. No tools, approval, persistence or compaction inside this loop. */
internal suspend fun LlmAdapter.requestWithRetry(
    request: LlmChatRequest,
    onEvent: suspend (AgentRunEvent) -> Unit,
    requireDelivery: Boolean,
    allowMediaOnly: () -> Boolean,
    onDraft: (StreamDraft) -> Unit,
): LlmChatResult {
    var retries = 0
    var current = request
    var correctedCalls = false
    var correctedReply = false
    while (true) {
        currentCoroutineContext().ensureActive()
        var failure: ProviderRequestException? = null
        val result = try {
            streamChat(current, onDraft)
        } catch (e: ProviderRequestException) {
            failure = e
            null
        }
        currentCoroutineContext().ensureActive()
        val issue = result?.issue(requireDelivery) ?: failure?.issue
        val empty = issue == ReplyIssue.EMPTY || issue == ReplyIssue.THOUGHT_ONLY
        val fixReply = empty || issue == ReplyIssue.DELIVERY_REQUIRED
        if (result != null) {
            if (issue == null || empty && !requireDelivery && allowMediaOnly()) return result
            onEvent(AgentRunEvent.RequestLogged(result.requestLog.copy(errorMessage = issue.label)))
        } else {
            val error = requireNotNull(failure)
            onEvent(AgentRunEvent.RequestLogged(error.requestLog))
            if (!error.retryable) throw error
        }
        val waitMs = maxOf(1000L shl retries, failure?.retryAfterMillis ?: 0L)
        val fixCalls = issue == ReplyIssue.TOOL_ARGUMENTS
        if (retries >= MAX_RETRIES || waitMs > MODEL_RETRY_MAX_WAIT_MS || issue == ReplyIssue.TRUNCATED ||
            (fixCalls && correctedCalls) || (fixReply && correctedReply)) {
            if (fixCalls) onDraft(StreamDraft())
            if (failure != null) throw failure
            throw InterruptedReply(requireNotNull(result).completionState, requireNotNull(issue))
        }
        onDraft(StreamDraft())
        if (fixCalls || fixReply) {
            if (fixCalls) correctedCalls = true else correctedReply = true
            current = request.correct(requireNotNull(issue)).also { requireContextFits(it) }
        }
        onEvent(AgentRunEvent.ModelRetry(failure?.failureStatus, ++retries, MAX_RETRIES, waitMs, issue = issue))
        delay(waitMs)
    }
}
