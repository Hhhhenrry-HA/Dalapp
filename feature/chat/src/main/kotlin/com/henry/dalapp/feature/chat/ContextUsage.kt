package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.storage.AppSettings

internal data class CacheHits(val hits: Long, val input: Long) {
    val fraction: Double get() = hits.toDouble() / input
}

internal data class ConversationCache(val last: CacheHits?, val total: CacheHits)

/** Main requests in the selected transcript, including tool steps and history before compaction. */
internal fun conversationCache(history: List<AgentMessage>): ConversationCache? {
    var lastHits: Int? = null
    var lastInput = 0
    var hits = 0L
    var input = 0L
    for (message in history) {
        if (message.role != MessageRole.ASSISTANT || message.isStreaming || message.isError ||
            DeliverResponseProtocol.isPreludeCall(message)) continue
        // Do not label an older request as the last one if this provider omitted cache usage.
        lastInput = message.usage?.promptTokens ?: 0
        lastHits = message.usage?.cachedPromptTokens?.takeIf { lastInput > 0 && it in 0..lastInput }
        if (lastHits == null) continue
        hits += lastHits
        input += lastInput
    }
    if (input == 0L) return null
    return ConversationCache(
        last = lastHits?.let { CacheHits(it.toLong(), lastInput.toLong()) },
        total = CacheHits(hits, input),
    )
}

/** An unavailable estimate is not a zero-token request with the entire window free. */
sealed interface ContextUsage {
    data object Pending : ContextUsage
    data object Unavailable : ContextUsage
    data class Ready(val estimate: Int, val lastInput: Int? = null) : ContextUsage
}

internal fun ContextUsage.withDraft(cost: Int, editing: Boolean): ContextUsage {
    if (this !is ContextUsage.Ready || !editing) return this
    return ContextUsage.Ready((estimate.toLong() + cost).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
}

// Identity also covers changes not exposed by ChatUiState, e.g. memory, SSH credentials and MCP tools.
internal class ContextInput(
    val owner: String?,
    val messages: List<AgentMessage>,
    val preset: ModelPreset?,
    val settings: AppSettings,
    val environment: EnvironmentStatus?,
    val nextTurn: NextTurnPrelude?,
)

internal class ContextDisplay(
    private val input: ContextInput,
    private val estimate: Int?,
    private val sample: LastMainInput?,
    private val actual: Int?,
) {
    fun forState(state: ChatUiState, current: ContextInput?, measured: LastMainInput?): ContextUsage {
        if (input !== current || input.owner != state.currentConversation?.id || input.messages != state.messages ||
            input.settings != state.settings || input.environment != state.workspaceStatus ||
            input.preset != state.activePreset?.copy(reasoningLevel = state.activeReasoningLevel) ||
            (input.nextTurn == null) != state.isGenerating
        ) return ContextUsage.Pending
        if (estimate == null) return ContextUsage.Unavailable
        val last = actual.takeIf {
            sample != null && sample === measured && !state.isGenerating && !state.isCompacting && !state.saving &&
                state.draftInsertion == null
        }
        return ContextUsage.Ready(estimate, last)
    }
}
