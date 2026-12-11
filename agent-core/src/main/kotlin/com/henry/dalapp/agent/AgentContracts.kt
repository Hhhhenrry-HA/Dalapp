package com.henry.dalapp.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.UUID

val AgentJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
enum class ProviderType(val label: String, val defaultBaseUrl: String) {
    OPENAI_COMPATIBLE("OpenAI 兼容", "https://api.openai.com/v1"),
    OPENAI_RESPONSES("OpenAI Responses", "https://api.openai.com/v1"),
    ANTHROPIC("Anthropic Claude", "https://api.anthropic.com"),
    GOOGLE("Google Gemini", "https://generativelanguage.googleapis.com"),
    GOOGLE_VERTEX("Google Vertex 中转", "https://generativelanguage.googleapis.com"),
}

@Serializable
enum class ReasoningLevel(val labelZh: String) {
    OFF("关闭"),
    AUTO("自动"),
    LOW("低"),
    MEDIUM("中"),
    HIGH("高"),
    XHIGH("极高");

    val isEnabled: Boolean get() = this != OFF
}

@Serializable
enum class ApprovalMode(val labelZh: String, val descZh: String) {
    ASK("默认权限", "写入文件、修改数据或执行命令前先确认"),
    AUTO("完全权限", "工具与文件操作直接执行，不再逐项弹窗"),
}

@Serializable
data class ModelPreset(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val provider: ProviderType = ProviderType.OPENAI_COMPATIBLE,
    val baseUrl: String = provider.defaultBaseUrl,
    val apiKey: String = "",
    val model: String = "",
    val contextLength: Int = 128_000,
    val maxOutputTokens: Int = 16_384,
    val supportsReasoning: Boolean = true,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val temperature: Double? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
enum class MessageRole {
    USER,
    ASSISTANT,
    TOOL,
    NOTICE,
    CHECKPOINT,
}

@Serializable
data class ThoughtBlock(
    val label: String = "思考",
    val text: String,
)

@Serializable
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
    val providerId: String? = null,
)

@Serializable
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

@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedPromptTokens: Int = 0,
    val reasoningTokens: Int = 0,
) {
    val totalTokens: Int get() = promptTokens + completionTokens
}

@Serializable
enum class AttachmentKind {
    IMAGE,
    TEXT_DOCUMENT,
    BINARY,
}

@Serializable
data class MessageAttachment(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val mimeType: String,
    val localPath: String,
    val kind: AttachmentKind = AttachmentKind.BINARY,
    val sizeBytes: Long = 0L,
) {
    companion object {
        /** 单个附件上限：导入时拒绝，发送给模型时同样按此判定。 */
        const val MAX_BYTES: Long = 20L * 1024 * 1024
    }
}

@Serializable
data class AgentMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: MessageRole,
    val content: String = "",
    val attachments: List<MessageAttachment> = emptyList(),
    val thoughts: List<ThoughtBlock> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolStatus: ToolOutcomeStatus? = null,
    val providerPayloadJson: String? = null,
    val usage: TokenUsage? = null,
    val modelName: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val isError: Boolean = false,
    val isStreaming: Boolean = false,
    val translation: String? = null,
) {
    fun hasVisibleText(): Boolean = content.isNotBlank()
}

@Serializable
data class ToolDefinition(
    val name: String,
    val description: String,
    val parametersSchema: JsonObject,
    val readOnly: Boolean = true,
)

data class ToolExecutionResult(
    val status: ToolOutcomeStatus,
    val contentJson: String,
    val summary: String = "",
    /** 工具产出的文件（如生成的图片），随工具结果消息一并持久化与展示。 */
    val attachments: List<MessageAttachment> = emptyList(),
)

@Serializable
data class RequestLogEntry(
    val id: String = UUID.randomUUID().toString(),
    val conversationId: String? = null,
    val provider: ProviderType,
    val model: String,
    val url: String,
    val statusCode: Int? = null,
    val durationMs: Long = 0L,
    val usage: TokenUsage? = null,
    val requestBodyPreview: String = "",
    val responsePreview: String = "",
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

data class StreamDraft(
    val text: String = "",
    val thoughts: List<ThoughtBlock> = emptyList(),
    val provisionalToolCalls: List<ToolCall> = emptyList(),
)

data class LlmChatRequest(
    val preset: ModelPreset,
    val systemPrompt: String,
    val messages: List<AgentMessage>,
    val tools: List<ToolDefinition> = emptyList(),
    val conversationId: String? = null,
    val reasoningLevel: ReasoningLevel = preset.reasoningLevel,
)

enum class CompletionState {
    COMPLETE,
    TRUNCATED,
    INCOMPLETE,
}

data class LlmChatResult(
    val text: String,
    val thoughts: List<ThoughtBlock> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val providerPayloadJson: String? = null,
    val usage: TokenUsage? = null,
    val finishReason: String? = null,
    val completionState: CompletionState = CompletionState.COMPLETE,
    val requestLog: RequestLogEntry,
)

interface LlmAdapter {
    suspend fun streamChat(
        request: LlmChatRequest,
        onDraft: (StreamDraft) -> Unit = {},
    ): LlmChatResult

    suspend fun fetchModels(preset: ModelPreset): List<String>
}
