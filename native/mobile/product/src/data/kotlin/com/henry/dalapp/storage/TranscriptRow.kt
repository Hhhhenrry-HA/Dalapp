package com.henry.dalapp.agent

import com.henry.dalapp.contract.resident.WireTranslation
import java.util.UUID

enum class MessageRole {
    USER,
    ASSISTANT,
    TOOL,
    NOTICE,
    CHECKPOINT,
}

data class ThoughtBlock(
    val label: String = "思考",
    val text: String,
)

data class ToolCall(val id: String, val name: String, val argumentsJson: String)

enum class ToolOutcomeStatus {
    PENDING,
    AWAITING_APPROVAL,
    RUNNING,
    SUCCEEDED,
    FAILED,
    SKIPPED,
    STOPPED,
    UNCONFIRMED,
}

data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    /** Null means no cache-read count was reported. A reported zero is a measured miss. */
    val cachedPromptTokens: Int? = null,
    val reasoningTokens: Int = 0,
) {
    val totalTokens: Int get() = promptTokens + completionTokens
}

data class ReplyRecovery(val receipts: Int, val hasPrefix: Boolean = false)

internal data class AgentMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: MessageRole,
    val content: String = "",
    val attachments: List<MessageAttachment> = emptyList(),
    val thoughts: List<ThoughtBlock> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolStatus: ToolOutcomeStatus? = null,
    val usage: TokenUsage? = null,
    val modelName: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val isError: Boolean = false,
    val isStreaming: Boolean = false,
    val translateKey: String? = null,
    val translation: WireTranslation? = null,
    val recovery: ReplyRecovery? = null,
    val forwarded: Boolean = false,
)
