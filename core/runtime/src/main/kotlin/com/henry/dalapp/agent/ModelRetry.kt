package com.henry.dalapp.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

private const val MAX_RETRIES = 3
const val MODEL_RETRY_MAX_WAIT_MS = 30_000L

/** One budget per model step. Tool execution, approval, compaction and writes stay outside this loop. */
internal suspend fun LlmAdapter.requestWithRetry(
    request: LlmChatRequest,
    onEvent: suspend (AgentRunEvent) -> Unit,
    onDraft: (StreamDraft) -> Unit,
): LlmChatResult {
    var retries = 0
    var receivedOutput = false
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            return streamChat(request) { draft ->
                if (draft.text.isNotEmpty() || draft.thoughts.isNotEmpty() || draft.provisionalToolCalls.isNotEmpty()) {
                    receivedOutput = true
                }
                onDraft(draft)
            }
        } catch (failure: ProviderRequestException) {
            currentCoroutineContext().ensureActive()
            onEvent(AgentRunEvent.RequestLogged(failure.requestLog))
            if (!failure.retryable || receivedOutput || retries >= MAX_RETRIES) throw failure
            val waitMs = maxOf(1000L shl retries, failure.retryAfterMillis ?: 0L)
            if (waitMs > MODEL_RETRY_MAX_WAIT_MS) throw failure
            onEvent(AgentRunEvent.ModelRetry(failure.failureStatus, ++retries, MAX_RETRIES, waitMs))
            delay(waitMs)
        }
    }
}
