package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.env.SshEnvironmentConfig
import kotlinx.serialization.encodeToString
import java.security.MessageDigest
import java.util.Base64

/** In-memory comparison only: retain no request text, attachments, or credentials in the usage sample. */
internal data class ContextFingerprint private constructor(private val digest: String) {
    companion object {
        fun of(request: LlmChatRequest, ssh: List<SshEnvironmentConfig>, committedReply: List<AgentMessage> = emptyList()): ContextFingerprint {
            val hash = MessageDigest.getInstance("SHA-256")
            fun append(value: String) {
                hash.update(value.toByteArray(Charsets.UTF_8))
                hash.update(0.toByte())
            }
            fun appendRecord(record: AgentMessage) {
                // Usage and translation are display metadata, not input to the model.
                append(AgentJson.encodeToString(record.copy(usage = null, translation = null)))
            }
            append(AgentJson.encodeToString(request.conversationId))
            // The model sees names and IDs, not credential or host-key changes on authorized devices.
            for (device in ssh) {
                append(AgentJson.encodeToString(SshEnvironmentConfig.serializer(), device.copy(updatedAt = 0L)))
                append(device.assistantHostKey.orEmpty())
            }
            append(AgentJson.encodeToString(request.preset.copy(reasoningLevel = request.reasoningLevel)))
            append(AgentJson.encodeToString(request.systemPrompt))
            append(AgentJson.encodeToString(request.tools))
            request.messages.forEach(::appendRecord)
            committedReply.forEach(::appendRecord)
            return ContextFingerprint(Base64.getEncoder().encodeToString(hash.digest()))
        }
    }
}

/** A last-input count only describes its exact main request plus its own committed reply batch. */
internal class LastMainInput private constructor(
    private val fingerprint: ContextFingerprint,
    private val finalRecordId: String,
    private val recordCount: Int,
    private val tokens: Int,
) {
    fun tokensFor(request: LlmChatRequest, ssh: List<SshEnvironmentConfig> = emptyList()): Int? {
        if (request.messages.size != recordCount || request.messages.lastOrNull()?.id != finalRecordId) return null
        return tokens.takeIf { ContextFingerprint.of(request, ssh) == fingerprint }
    }

    companion object {
        fun completed(request: LlmChatRequest?, produced: List<AgentMessage>, ssh: List<SshEnvironmentConfig> = emptyList()): LastMainInput? {
            if (request?.conversationId == null) return null
            val index = produced.indexOfLast { it.role == MessageRole.ASSISTANT }
            if (index < 0) return null
            val reply = produced[index]
            if (reply.isStreaming || reply.isError) return null
            val tokens = reply.usage?.promptTokens?.takeIf { it > 0 } ?: return null
            val batch = produced.subList(index, produced.size)
            if (reply.toolCalls.isEmpty()) {
                if (batch.size != 1 || (!reply.hasVisibleText() && reply.attachments.isEmpty())) return null
            } else {
                // Delivery deliberately ends the loop with a tool batch rather than another model request.
                val byCall = ToolReceipts(batch)[reply.id]
                if (batch.size != reply.toolCalls.size + 1 || reply.toolCalls.any { call ->
                        DeliverResponseProtocol.deliveredBodyOrNull(call, byCall[call.id]) == null
                    }
                ) return null
            }
            return LastMainInput(ContextFingerprint.of(request, ssh, batch), batch.last().id, request.messages.size + batch.size, tokens)
        }
    }
}
