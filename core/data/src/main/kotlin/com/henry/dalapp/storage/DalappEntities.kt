package com.henry.dalapp.storage

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Fts4
import androidx.room.Index
import androidx.room.PrimaryKey
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelListAuth
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ReplyRecovery
import com.henry.dalapp.agent.validExpression
import com.henry.dalapp.agent.ThoughtBlock
import com.henry.dalapp.agent.TokenUsage
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.SshAuthType
import com.henry.dalapp.env.SshEnvironmentConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val presetId: String? = null,
    val reasoningLevel: String = ReasoningLevel.AUTO.name,
    val approvalMode: String = ApprovalMode.ASK.name,
    val journalHomeKey: String? = null,
    // Existing Room column retained as the one-time sidebar migration seed.
    val pinned: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["conversationId", "position"])],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val position: Int,
    val role: String,
    val content: String,
    val attachmentsJson: String = "[]",
    val thoughtsJson: String = "[]",
    val toolCallsJson: String = "[]",
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolStatus: String? = null,
    val providerPayloadJson: String? = null,
    val usageJson: String? = null,
    val modelName: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val isError: Boolean = false,
    val translation: String? = null,
    val compactionJson: String? = null,
    val delegationSourceJson: String? = null,
    val conversationNoticeJson: String? = null,
    @ColumnInfo(defaultValue = "NULL") val expressionJson: String? = null,
    @ColumnInfo(defaultValue = "NULL") val recoveryJson: String? = null,
    @ColumnInfo(defaultValue = "0") val requiresReview: Boolean = false,
)

@Entity(tableName = "provider_profiles")
data class ProviderProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val provider: String,
    val baseUrl: String,
    val apiKey: String,
    val modelListAuth: String,
    val updatedAt: Long,
)

@Entity(
    tableName = "provider_models",
    foreignKeys = [
        ForeignKey(
            entity = ProviderProfileEntity::class,
            parentColumns = ["id"],
            childColumns = ["profileId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["profileId", "sortOrder"])],
)
data class ProviderModelEntity(
    @PrimaryKey val id: String,
    val profileId: String,
    val modelId: String,
    val displayName: String,
    val contextLength: Int,
    val maxOutputTokens: Int,
    val supportsVision: Boolean,
    val supportsReasoning: Boolean,
    val supportsTools: Boolean,
    val reasoningLevel: String,
    val temperature: Double?,
    val sortOrder: Int,
)

@Entity(
    tableName = "request_logs",
    indices = [Index(value = ["createdAt"])],
)
data class RequestLogEntity(
    @PrimaryKey val id: String,
    val conversationId: String?,
    val provider: String,
    val model: String,
    val url: String,
    val statusCode: Int?,
    val durationMs: Long,
    val promptTokens: Int,
    val completionTokens: Int,
    val cachedPromptTokens: Int,
    val reasoningTokens: Int,
    val requestBodyPreview: String,
    val responsePreview: String,
    val errorMessage: String?,
    val createdAt: Long,
)

@Entity(tableName = "memory_docs", indices = [androidx.room.Index(value = ["scope", "path"])])
data class MemoryDocEntity(
    @PrimaryKey(autoGenerate = true) val rowid: Long = 0,
    val path: String,
    val title: String,
    val body: String,
    val updatedAt: Long,
    val scope: String,
)

@Fts4(contentEntity = MemoryDocEntity::class)
@Entity(tableName = "memory_docs_fts")
data class MemoryDocFtsEntity(
    val path: String,
    val title: String,
    val body: String,
)

@Entity(tableName = "mcp_servers")
data class McpServerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val url: String,
    val encryptedHeadersJson: String = "",
    val enabled: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "ssh_environments")
data class SshEnvironmentEntity(
    @PrimaryKey val id: String,
    val name: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: String = SshAuthType.PASSWORD.name,
    val encryptedPassword: String = "",
    val encryptedPrivateKeyPem: String = "",
    val encryptedPassphrase: String = "",
    val remoteRootDir: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
    val assistantGrant: String? = null,
)

data class MessageSearchHit(
    val messageId: String,
    val conversationId: String,
    val conversationTitle: String,
    val position: Int,
    val role: String,
    val content: String,
    val createdAt: Long,
    val delegated: Boolean,
)

fun MessageEntity.toDomain(): AgentMessage = AgentMessage(
    id = id,
    role = runCatching { MessageRole.valueOf(role) }.getOrDefault(MessageRole.USER),
    content = content,
    attachments = runCatching { AgentJson.decodeFromString<List<MessageAttachment>>(attachmentsJson) }.getOrDefault(emptyList()),
    thoughts = runCatching { AgentJson.decodeFromString<List<ThoughtBlock>>(thoughtsJson) }.getOrDefault(emptyList()),
    toolCalls = runCatching { AgentJson.decodeFromString<List<ToolCall>>(toolCallsJson) }.getOrDefault(emptyList()),
    toolCallId = toolCallId,
    toolName = toolName,
    toolStatus = toolStatus?.let { runCatching { ToolOutcomeStatus.valueOf(it) }.getOrNull() },
    providerPayloadJson = providerPayloadJson,
    usage = usageJson?.let { runCatching { AgentJson.decodeFromString<TokenUsage>(it) }.getOrNull() },
    modelName = modelName,
    createdAt = createdAt,
    isError = isError,
    isStreaming = false,
    translation = translation,
    compaction = compactionJson?.let { AgentJson.decodeFromString<com.henry.dalapp.agent.CompactionRecord>(it) },
    conversationNotice = conversationNoticeJson?.let { AgentJson.decodeFromString<com.henry.dalapp.agent.ConversationNotice>(it) },
    delegationSource = delegationSourceJson?.let { AgentJson.decodeFromString<com.henry.dalapp.agent.DelegationSource>(it) },
    expression = expressionJson?.let { AgentJson.decodeFromString<ReplyLayout>(it) },
    recovery = recoveryJson?.let { AgentJson.decodeFromString<ReplyRecovery>(it) },
    requiresReview = requiresReview,
).also { check(it.validStoredMessage()) { "Invalid stored message metadata" } }

internal fun AgentMessage.validStoredMessage(): Boolean = validExpression() &&
    (role == MessageRole.NOTICE || recovery == null && !requiresReview)

fun AgentMessage.toEntity(conversationId: String, position: Int): MessageEntity {
    require(validStoredMessage()) { "Invalid message metadata" }
    return MessageEntity(
        id = id,
        conversationId = conversationId,
        position = position,
        role = role.name,
        content = content,
        attachmentsJson = AgentJson.encodeToString(attachments),
        thoughtsJson = AgentJson.encodeToString(thoughts),
        toolCallsJson = AgentJson.encodeToString(toolCalls),
        toolCallId = toolCallId,
        toolName = toolName,
        toolStatus = toolStatus?.name,
        providerPayloadJson = providerPayloadJson,
        usageJson = usage?.let { AgentJson.encodeToString(it) },
        modelName = modelName,
        createdAt = createdAt,
        isError = isError,
        translation = translation,
        compactionJson = compaction?.let { AgentJson.encodeToString(it) },
        delegationSourceJson = delegationSource?.let { AgentJson.encodeToString(it) },
        conversationNoticeJson = conversationNotice?.let { AgentJson.encodeToString(it) },
        expressionJson = expression?.let { AgentJson.encodeToString(it) },
        recoveryJson = recovery?.let { AgentJson.encodeToString(it) },
        requiresReview = requiresReview,
    )
}

fun ProviderProfileEntity.toDomain(models: List<ProviderModel>): ProviderProfile = ProviderProfile(
    id = id,
    name = name,
    provider = ProviderType.valueOf(provider),
    baseUrl = baseUrl.readEndpoint(),
    apiKey = SecretCipher.decrypt(apiKey),
    modelListAuth = ModelListAuth.valueOf(modelListAuth),
    models = models,
    updatedAt = updatedAt,
)

fun ProviderProfile.toEntity(): ProviderProfileEntity = ProviderProfileEntity(
    id = id,
    name = effectiveName(),
    provider = provider.name,
    baseUrl = baseUrl.trim().ifBlank { provider.defaultBaseUrl }.storeEndpoint(),
    apiKey = SecretCipher.encrypt(apiKey),
    modelListAuth = modelListAuth.name,
    updatedAt = updatedAt,
)

fun ProviderModelEntity.toDomain(): ProviderModel = ProviderModel(
    id = id,
    modelId = modelId,
    displayName = displayName,
    contextLength = contextLength,
    maxOutputTokens = maxOutputTokens,
    supportsVision = supportsVision,
    supportsReasoning = supportsReasoning,
    supportsTools = supportsTools,
    reasoningLevel = runCatching { ReasoningLevel.valueOf(reasoningLevel) }.getOrDefault(ReasoningLevel.AUTO),
    temperature = temperature,
)

fun ProviderModel.toEntity(profileId: String, sortOrder: Int): ProviderModelEntity = ProviderModelEntity(
    id = id,
    profileId = profileId,
    modelId = modelId.trim(),
    displayName = effectiveDisplayName(),
    contextLength = contextLength,
    maxOutputTokens = maxOutputTokens,
    supportsVision = supportsVision,
    supportsReasoning = supportsReasoning,
    supportsTools = supportsTools,
    reasoningLevel = reasoningLevel.name,
    temperature = temperature,
    sortOrder = sortOrder,
)

fun McpServerEntity.toDomain(): McpServerConfig {
    val rawHeaders = SecretCipher.decrypt(encryptedHeadersJson)
    val parsed = if (rawHeaders.isEmpty()) emptyMap()
        else AgentJson.decodeFromString<Map<String, String>>(rawHeaders)
    return McpServerConfig(
        id = id,
        name = name,
        url = url.readEndpoint(),
        headers = parsed,
        enabled = enabled,
        updatedAt = updatedAt,
    )
}

fun McpServerConfig.toEntity(): McpServerEntity = McpServerEntity(
    id = id,
    name = name,
    url = url.storeEndpoint(),
    encryptedHeadersJson = if (headers.isEmpty()) "" else SecretCipher.encrypt(AgentJson.encodeToString(headers)),
    enabled = enabled,
    updatedAt = updatedAt,
)

@Serializable
private data class SshAssistantGrant(val version: Int, val hostKey: String, val assistantIds: Set<String>)

private fun String?.decodeAssistantGrant(): SshAssistantGrant? {
    if (this == null) return null
    return try {
        Json.decodeFromString<SshAssistantGrant>(this).takeIf { it.version == 1 && it.assistantIds.none(String::isBlank) }
    } catch (_: SerializationException) {
        null
    }
}

internal fun SshEnvironmentEntity.retainingGrants(keep: (String) -> Boolean): SshEnvironmentEntity {
    val grant = assistantGrant.decodeAssistantGrant() ?: return this
    val remaining = grant.assistantIds.filterTo(sortedSetOf(), keep)
    if (remaining == grant.assistantIds) return this
    return copy(assistantGrant = Json.encodeToString(grant.copy(assistantIds = remaining)))
}

fun SshEnvironmentEntity.toDomain(): SshEnvironmentConfig {
    val grant = assistantGrant.decodeAssistantGrant()
    val config = SshEnvironmentConfig(
        id = id,
        name = name,
        host = host,
        port = port,
        username = username,
        authType = SshAuthType.valueOf(authType),
        password = SecretCipher.decrypt(encryptedPassword),
        privateKeyPem = SecretCipher.decrypt(encryptedPrivateKeyPem),
        passphrase = SecretCipher.decrypt(encryptedPassphrase),
        remoteRootDir = remoteRootDir,
        updatedAt = updatedAt,
        assistantHostKey = grant?.hostKey,
        assistantIds = grant?.assistantIds.orEmpty(),
    )
    return if (grant == null || (config.hostVerified && (config.assistantIds.isEmpty() || config.assistantAllowed))) config else config.copy(assistantHostKey = null, assistantIds = emptySet())
}

fun SshEnvironmentConfig.toEntity(): SshEnvironmentEntity = SshEnvironmentEntity(
    id = id,
    name = name,
    host = host,
    port = port,
    username = username,
    authType = authType.name,
    encryptedPassword = SecretCipher.encrypt(password),
    encryptedPrivateKeyPem = SecretCipher.encrypt(privateKeyPem),
    encryptedPassphrase = SecretCipher.encrypt(passphrase),
    remoteRootDir = remoteRootDir,
    updatedAt = updatedAt,
    assistantGrant = if (hostVerified) Json.encodeToString(SshAssistantGrant(
        version = 1, hostKey = checkNotNull(assistantHostKey), assistantIds = assistantIds.toSortedSet(),
    )) else null,
)

// Old records used the same zero for unknown and measured zero. Encode only new measured zeroes distinctly.
private const val CACHE_REPORTED_ZERO = -1

internal fun RequestLogEntity.reportedCacheTokens(): Int? = when {
    promptTokens <= 0 -> null
    cachedPromptTokens == CACHE_REPORTED_ZERO -> 0
    cachedPromptTokens in 1..promptTokens -> cachedPromptTokens
    else -> null
}

fun RequestLogEntity.toDomain(): RequestLogEntry = RequestLogEntry(
    id = id,
    conversationId = conversationId,
    provider = runCatching { ProviderType.valueOf(provider) }.getOrDefault(ProviderType.OPENAI_COMPATIBLE),
    model = model,
    url = url,
    statusCode = statusCode,
    durationMs = durationMs,
    usage = if (promptTokens > 0 || completionTokens > 0 || reasoningTokens > 0) {
        TokenUsage(promptTokens, completionTokens, reportedCacheTokens(), reasoningTokens)
    } else {
        null
    },
    requestBodyPreview = requestBodyPreview,
    responsePreview = responsePreview,
    errorMessage = errorMessage,
    createdAt = createdAt,
)

fun RequestLogEntry.toEntity(): RequestLogEntity = RequestLogEntity(
    id = id,
    conversationId = conversationId,
    provider = provider.name,
    model = model,
    url = "",
    statusCode = statusCode,
    durationMs = durationMs,
    promptTokens = usage?.promptTokens ?: 0,
    completionTokens = usage?.completionTokens ?: 0,
    cachedPromptTokens = usage?.let { counts ->
        counts.cachedPromptTokens?.takeIf { counts.promptTokens > 0 && it in 0..counts.promptTokens }
            ?.let { if (it == 0) CACHE_REPORTED_ZERO else it }
    } ?: 0,
    reasoningTokens = usage?.reasoningTokens ?: 0,
    requestBodyPreview = "",
    responsePreview = "",
    errorMessage = errorMessage?.let { "" },
    createdAt = createdAt,
)
