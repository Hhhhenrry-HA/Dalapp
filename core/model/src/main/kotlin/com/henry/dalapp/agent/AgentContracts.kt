package com.henry.dalapp.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
    ;

    /** 拉取模型列表时可选的原生鉴权名；null 表示该协议只有 Bearer 一种。 */
    val nativeModelListAuthLabel: String?
        get() = when (this) {
            ANTHROPIC -> "x-api-key"
            GOOGLE, GOOGLE_VERTEX -> "Google API Key"
            OPENAI_COMPATIBLE, OPENAI_RESPONSES -> null
        }
}

/**
 * 拉取模型列表的鉴权方式，与生成请求的鉴权无关。
 * 中转站几乎都只认 `Authorization: Bearer`，所以默认 Bearer；直连官方 Anthropic / Google 时改为 NATIVE。
 */
@Serializable
enum class ModelListAuth { BEARER, NATIVE }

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

const val DEFAULT_MODEL_CONTEXT_LENGTH: Int = 256_000
const val DEFAULT_MODEL_MAX_OUTPUT_TOKENS: Int = 32_000

@Serializable
data class ProviderModel(
    val id: String = UUID.randomUUID().toString(),
    val modelId: String,
    val displayName: String = modelId,
    val contextLength: Int = DEFAULT_MODEL_CONTEXT_LENGTH,
    val maxOutputTokens: Int = DEFAULT_MODEL_MAX_OUTPUT_TOKENS,
    val supportsVision: Boolean = true,
    val supportsReasoning: Boolean = true,
    val supportsTools: Boolean = true,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val temperature: Double? = null,
) {
    fun effectiveDisplayName(): String = displayName.trim().ifBlank { modelId.trim() }
}

@Serializable
data class ProviderProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val provider: ProviderType = ProviderType.OPENAI_COMPATIBLE,
    val baseUrl: String = provider.defaultBaseUrl,
    val apiKey: String = "",
    val modelListAuth: ModelListAuth = ModelListAuth.BEARER,
    val models: List<ProviderModel> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    override fun toString() = "ProviderProfile(id=$id, provider=$provider)"

    fun effectiveName(): String = name.trim().ifBlank { provider.label }

    fun toPreset(model: ProviderModel): ModelPreset = ModelPreset(
        id = model.id,
        name = model.effectiveDisplayName(),
        provider = provider,
        baseUrl = baseUrl.trim().ifBlank { provider.defaultBaseUrl },
        apiKey = apiKey,
        modelListAuth = modelListAuth,
        model = model.modelId.trim(),
        contextLength = model.contextLength.coerceAtLeast(4_096),
        maxOutputTokens = model.maxOutputTokens.coerceAtLeast(256),
        supportsVision = model.supportsVision,
        supportsReasoning = model.supportsReasoning,
        supportsTools = model.supportsTools,
        reasoningLevel = if (model.supportsReasoning) model.reasoningLevel else ReasoningLevel.OFF,
        temperature = model.temperature,
        updatedAt = updatedAt,
        providerProfileId = id,
        providerName = effectiveName(),
    )

    fun toPresets(): List<ModelPreset> = models.map { toPreset(it) }
}

@Serializable
data class ModelPreset(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val provider: ProviderType = ProviderType.OPENAI_COMPATIBLE,
    val baseUrl: String = provider.defaultBaseUrl,
    val apiKey: String = "",
    val modelListAuth: ModelListAuth = ModelListAuth.BEARER,
    val model: String = "",
    val contextLength: Int = DEFAULT_MODEL_CONTEXT_LENGTH,
    val maxOutputTokens: Int = DEFAULT_MODEL_MAX_OUTPUT_TOKENS,
    val supportsVision: Boolean = true,
    val supportsReasoning: Boolean = true,
    val supportsTools: Boolean = true,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val temperature: Double? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val providerProfileId: String? = null,
    val providerName: String = "",
) {
    override fun toString() = "ModelPreset(id=$id, provider=$provider)"
}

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

/** The turn's public routing decision, retained even when execution never returns a receipt. */
@Serializable
data class ToolWorkspace(val id: String, val name: String) {
    fun receiptFields() = JsonObject(mapOf("workspace" to JsonPrimitive(id), "workspaceName" to JsonPrimitive(name)))
}

@Serializable
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
    val providerId: String? = null,
    val workspace: ToolWorkspace? = null,
) {
    fun wireId(): String = providerId?.ifBlank { id } ?: id
}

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
    /** Null means no cache-read count was reported. A reported zero is a measured miss. */
    val cachedPromptTokens: Int? = null,
    val reasoningTokens: Int = 0,
    /** Bound to the committed main reply, never synthesized from diagnostic totals. */
    val measurement: InputMeasurement? = null,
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
    val transcript: String = "",
    /** Request-only byte access for attachments stored outside the local filesystem. */
    @kotlinx.serialization.Transient val contentSource: (() -> ByteArray)? = null,
    /** A generated work product is available for inspection, not for delivery or recovery as a reply. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val awaitingReview: Boolean = false,
    /** Receipt facts that must survive reopening a message or forwarding its original handoff card. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val imageIssue: ImageDeliveryIssue? = null,
) {
    companion object {
        /** 单个附件上限：导入时拒绝，发送给模型时同样按此判定。 */
        const val MAX_BYTES: Long = 20L * 1024 * 1024
        const val MAX_BASE64_BYTES = ((MAX_BYTES + 2) / 3) * 4
    }
}

/** The failed request follows these receipts. hasPrefix only locates an uncommitted draft for removal. */
@Serializable
data class ReplyRecovery(val receipts: Int, val hasPrefix: Boolean = false)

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
    val compaction: CompactionRecord? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val delegationSource: DelegationSource? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val conversationNotice: ConversationNotice? = null,
    /** Request-only: generated group images may be represented by an omission note when the budget is full. */
    @kotlinx.serialization.Transient val optionalImages: Boolean = false,
    @kotlinx.serialization.Transient val privateToTurn: Boolean = false,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val expression: ReplyLayout? = null,
    /** Only the terminal notice of an interrupted private model step can offer continuation. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val recovery: ReplyRecovery? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val requiresReview: Boolean = false,
) {
    fun hasVisibleText(): Boolean = content.isNotBlank()

    fun forMediaDisplay(): AgentMessage = if (attachments.none { it.awaitingReview }) this
        else copy(attachments = attachments.filterNot { it.awaitingReview })
}

/** Counts model-visible history records, including communication events. Stable across branches and backup ID remapping. */
@Serializable
data class CompactionRecord(
    val before: Int,
    val after: Int,
    val archivedThrough: Int,
    val pinnedUser: Boolean = false,
    val skipped: Boolean = false,
    val error: String? = null,
    val turnStart: PrefixSummary? = null,
    val plan: String? = null,
    val restored: Boolean = false,
) {
    val applied: Boolean get() = !skipped && error == null
}

/** Only evidence predating the latest question is reusable when editing or regenerating it. */
@Serializable
data class PrefixSummary(val content: String, val archivedThrough: Int)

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
    val privateToTurn: Boolean = false,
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
    val workspaceRevisions: Map<String, Long> = emptyMap(),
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
