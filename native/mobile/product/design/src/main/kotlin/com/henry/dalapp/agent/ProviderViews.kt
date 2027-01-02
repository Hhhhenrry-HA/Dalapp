package com.henry.dalapp.agent

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class ProviderType(val label: String) {
    OPENAI_COMPATIBLE("OpenAI 兼容"),
    OPENAI_RESPONSES("OpenAI Responses"),
    ANTHROPIC("Anthropic Claude"),
    GOOGLE("Google Gemini"),
    GOOGLE_VERTEX("Google Vertex 中转"),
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
    val baseUrl: String = "",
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
        baseUrl = baseUrl,
        apiKey = apiKey,
        modelListAuth = modelListAuth,
        model = model.modelId,
        contextLength = model.contextLength,
        maxOutputTokens = model.maxOutputTokens,
        supportsVision = model.supportsVision,
        supportsReasoning = model.supportsReasoning,
        supportsTools = model.supportsTools,
        reasoningLevel = model.reasoningLevel,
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
    val baseUrl: String = "",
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
