package com.henry.dalapp.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject

private const val MAX_RETRIES = 3
const val MODEL_RETRY_MAX_WAIT_MS = 30_000L

private fun LlmChatResult.issue(): ReplyIssue? = when {
    completionState != CompletionState.COMPLETE && (toolCalls.isNotEmpty() ||
        finishReason == "MALFORMED_FUNCTION_CALL" || finishReason == "UNEXPECTED_TOOL_CALL") -> ReplyIssue.TOOL_ARGUMENTS
    completionState == CompletionState.TRUNCATED -> ReplyIssue.TRUNCATED
    completionState != CompletionState.COMPLETE -> ReplyIssue.INCOMPLETE
    toolCalls.any { call ->
        call.name.isBlank() || try {
            AgentJson.parseToJsonElement(call.argumentsJson.ifBlank { "{}" }) !is JsonObject
        } catch (_: IllegalArgumentException) { true }
    } -> ReplyIssue.TOOL_ARGUMENTS
    toolCalls.isNotEmpty() || text.isNotBlank() -> null
    thoughts.isNotEmpty() -> ReplyIssue.THOUGHT_ONLY
    else -> ReplyIssue.EMPTY
}

private fun LlmChatRequest.recover(prefix: String, issue: ReplyIssue): LlmChatRequest {
    val instruction = when {
        issue == ReplyIssue.TOOL_ARGUMENTS -> "上一批工具调用格式不完整，整批均未执行。请重新生成完整的工具调用，参数必须是 JSON 对象。"
        prefix.isNotEmpty() -> "上条回复中断。请从断点接着写，不重复已显示的内容。"
        tools.any { it.name == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL } -> DeliverResponseProtocol.DELIVERY_FINAL_STEP
        else -> "上条回复没有完整结果。请继续未完成的工作，完成后给出正文。"
    }
    val context = if (prefix.isEmpty()) messages else messages + AgentMessage(role = MessageRole.ASSISTANT, content = prefix)
    return copy(messages = context + AgentMessage(role = MessageRole.USER,
        content = "$instruction 已有工具回执的操作不要重复执行。"))
}

private fun joinReply(prefix: String, text: String): String = when {
    prefix.isEmpty() || text.startsWith(prefix) -> text
    else -> prefix + text
}

/** One retry budget per model step. No tools, approval, persistence or compaction inside this loop. */
internal suspend fun LlmAdapter.requestWithRetry(
    request: LlmChatRequest,
    onEvent: suspend (AgentRunEvent) -> Unit,
    allowMediaOnly: () -> Boolean,
    initialPrefix: String = "",
    onDraft: (StreamDraft) -> Unit,
): LlmChatResult {
    var retries = 0
    var prefix = initialPrefix
    var current = if (prefix.isEmpty()) request else request.recover(prefix, ReplyIssue.DISCONNECTED).also { requireContextFits(it) }
    var continued = false
    var corrected = false
    while (true) {
        currentCoroutineContext().ensureActive()
        var partial = StreamDraft()
        var failure: ProviderRequestException? = null
        val result = try {
            streamChat(current) { draft ->
                partial = draft
                onDraft(if (prefix.isEmpty()) draft else draft.copy(text = joinReply(prefix, draft.text)))
            }
        } catch (e: ProviderRequestException) {
            failure = e
            null
        }
        currentCoroutineContext().ensureActive()
        val issue = result?.issue() ?: failure?.issue
        if (result != null && !continued && (issue == ReplyIssue.EMPTY || issue == ReplyIssue.THOUGHT_ONLY) && allowMediaOnly()) return result
        if (result != null && issue == null) {
            if (prefix.isEmpty()) return result
            // A native text-only payload contains just the suffix. Rebuild it from the joined text.
            return result.copy(text = joinReply(prefix, result.text),
                providerPayloadJson = result.providerPayloadJson.takeIf { result.toolCalls.isNotEmpty() })
        }
        if (result != null) {
            partial = StreamDraft(result.text, result.thoughts, result.toolCalls)
            val detail = requireNotNull(issue).label
            onEvent(AgentRunEvent.RequestLogged(result.requestLog.copy(errorMessage = detail)))
        } else {
            val error = requireNotNull(failure)
            onEvent(AgentRunEvent.RequestLogged(error.requestLog))
            if (!error.retryable) throw error
        }
        val waitMs = maxOf(1000L shl retries, failure?.retryAfterMillis ?: 0L)
        val fixCalls = issue == ReplyIssue.TOOL_ARGUMENTS || partial.provisionalToolCalls.isNotEmpty()
        val resume = !fixCalls && (partial.text.isNotBlank() || issue == ReplyIssue.TRUNCATED ||
            issue == ReplyIssue.EMPTY || issue == ReplyIssue.THOUGHT_ONLY)
        if (retries >= MAX_RETRIES || waitMs > MODEL_RETRY_MAX_WAIT_MS || (fixCalls && corrected) || (resume && continued)) {
            if (fixCalls) onDraft(StreamDraft(text = prefix))
            else if (partial.text.isNotBlank()) onDraft(partial.copy(text = joinReply(prefix, partial.text)))
            if (failure != null) throw failure
            throw InterruptedReply(requireNotNull(result).completionState, requireNotNull(issue))
        }
        val previous = current
        if (fixCalls) {
            corrected = true
            current = request.recover(prefix, ReplyIssue.TOOL_ARGUMENTS)
        } else if (resume) {
            continued = true
            if (partial.text.isNotBlank()) prefix = joinReply(prefix, partial.text)
            current = request.recover(prefix, issue ?: ReplyIssue.DISCONNECTED)
        }
        onDraft(StreamDraft(text = prefix))
        if (current !== previous) requireContextFits(current)
        onEvent(AgentRunEvent.ModelRetry(failure?.failureStatus, ++retries, MAX_RETRIES, waitMs,
            issue = issue, continuing = prefix.isNotEmpty()))
        delay(waitMs)
    }
}
