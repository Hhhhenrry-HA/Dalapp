package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ContextTokens
import com.henry.dalapp.agent.ConversationUsage
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.TurnAttachmentTool
import com.henry.dalapp.agent.conversationUsage
import com.henry.dalapp.agent.InputProjection
import com.henry.dalapp.agent.InputSource
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.RegenerationDraft
import com.henry.dalapp.storage.hasLocalTurnFile

/** An unavailable estimate is not a zero-token request with the entire window free. */
sealed interface ContextUsage {
    data object Pending : ContextUsage
    data object Unavailable : ContextUsage
    data class Ready(val estimate: Int, val reported: Boolean = false) : ContextUsage
}

/** Empty private history reads zero at rest. A draft immediately pays the fixed prompt and tools again. */
internal fun ContextUsage.withDraft(cost: Int, emptyHistory: Boolean): ContextUsage {
    if (cost == 0 && emptyHistory) return ContextUsage.Ready(0)
    if (this !is ContextUsage.Ready || cost == 0) return this
    return copy(estimate = (estimate.toLong() + cost).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), reported = false)
}

internal fun draftInputCost(preset: ModelPreset?, text: String, files: List<MessageAttachment>, hosted: Boolean): Int {
    if (preset == null || (text.isBlank() && files.isEmpty())) return 0
    val registersReader = if (hosted) files.isNotEmpty() else files.any(MessageAttachment::hasLocalTurnFile)
    val tools = if (preset.supportsTools && registersReader) listOf(
        TurnAttachmentTool.schema, com.henry.dalapp.env.importAttachmentDefinition,
    ) else emptyList()
    val question = AgentMessage(role = MessageRole.USER, content = text.trim(), attachments = files)
    return ContextTokens.estimate(LlmChatRequest(preset, "", listOf(question), tools))
}

/** Keep the transcript being regenerated separate from the still-effective committed receipts. */
internal data class PrivateChatTranscript(
    val committed: List<AgentMessage> = emptyList(),
    val visible: List<AgentMessage> = committed,
    val usage: ConversationUsage = conversationUsage(committed),
) {
    fun showing(draft: RegenerationDraft?): PrivateChatTranscript {
        if (draft == null) return this
        val question = committed.indexOfLast { it.id == draft.questionId }
        if (question < 0) return this
        val edit = draft.messages.firstOrNull()?.takeIf { it.role == MessageRole.USER }
            ?: return copy(visible = committed.take(question + 1) + draft.messages)
        val input = committed[question].copy(content = edit.content, translation = null)
        return copy(visible = committed.take(question) + input + draft.messages.drop(1))
    }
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
    private val projection: InputProjection?,
) {
    fun forState(state: ChatUiState, current: ContextInput?): ContextUsage {
        if (input !== current || input.owner != state.currentConversation?.id || input.messages != state.messages ||
            input.settings != state.settings || input.environment != state.workspaceStatus ||
            input.preset != state.activePreset?.copy(reasoningLevel = state.activeReasoningLevel) ||
            (input.nextTurn == null) != state.isGenerating
        ) return ContextUsage.Pending
        val value = projection ?: return ContextUsage.Unavailable
        return ContextUsage.Ready(value.tokens, value.source == InputSource.REPORTED)
    }
}
