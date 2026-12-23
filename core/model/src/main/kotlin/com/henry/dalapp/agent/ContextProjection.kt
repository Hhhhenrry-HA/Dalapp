package com.henry.dalapp.agent

import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** The owning message supplies the provider count and defines the end of this measured prefix. */
@Serializable
data class InputMeasurement(val estimatedAtSend: Int, val fingerprint: String)

enum class InputSource { REPORTED, PROJECTED, ESTIMATED }

data class InputProjection(val tokens: Int, val source: InputSource = InputSource.ESTIMATED)

/** Optional per-turn tool: its presence changes the estimate, not the reusable history identity. */
const val TURN_ATTACHMENT_TOOL_NAME = "read_turn_attachment"
const val IMPORT_ATTACHMENT_TOOL_NAME = "import_attachment"

/** Local and hosted chats share one calibration rule. Never price a different request with an old receipt. */
object ContextProjection {
    fun measure(request: LlmChatRequest): InputMeasurement =
        InputMeasurement(ContextTokens.estimate(request), fingerprint(request, request.messages))

    fun project(request: LlmChatRequest): InputProjection {
        val estimate = ContextTokens.estimate(request)
        val history = request.messages
        for (index in history.indices.reversed()) {
            val reply = history[index]
            if (reply.role == MessageRole.CHECKPOINT && reply.compaction?.applied == true) break
            if (reply.role != MessageRole.ASSISTANT || reply.isStreaming || reply.isError ||
                DeliverResponseProtocol.isPreludeCall(reply)) continue
            val usage = reply.usage ?: continue
            if (usage.promptTokens <= 0) continue
            // An unmeasured retry can contain transient recovery text. Do not bind it to the visible prefix.
            val anchor = usage.measurement ?: break
            if (anchor.estimatedAtSend !in 1 until Int.MAX_VALUE || estimate == Int.MAX_VALUE ||
                anchor.fingerprint != fingerprint(request, history.subList(0, index))) break
            val delta = estimate.toLong() - anchor.estimatedAtSend
            val projected = usage.promptTokens + delta
            if (projected <= 0) break
            return InputProjection(projected.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                if (delta == 0L) InputSource.REPORTED else InputSource.PROJECTED)
        }
        return InputProjection(estimate)
    }

    // Hash only request identity and replayable data. No API keys, SSH secrets, translated UI text or usage.
    private fun fingerprint(request: LlmChatRequest, prefix: List<AgentMessage>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun append(value: String) {
            hash.update(value.toByteArray(Charsets.UTF_8))
            hash.update(0.toByte())
        }
        // Older measurements counted all images. Do not subtract those estimates from the selected-image price.
        append("request-image-budget-v1")
        append(AgentJson.encodeToString(request.conversationId))
        append(AgentJson.encodeToString(request.workspaceRevisions.toSortedMap().toMap()))
        append(AgentJson.encodeToString(request.preset.copy(apiKey = "", updatedAt = 0L, reasoningLevel = request.reasoningLevel)))
        append(request.systemPrompt)
        if (request.preset.supportsTools) {
            // The attachment tools come and go together with the current input.
            append(AgentJson.encodeToString(request.tools.filterNot {
                it.name == TURN_ATTACHMENT_TOOL_NAME || it.name == IMPORT_ATTACHMENT_TOOL_NAME
            }))
        }
        for (record in HistoryProjector.activeSlice(prefix, request.preset)) {
            append(AgentJson.encodeToString(record.copy(translation = null, usage = null)))
            if (record.optionalImages) append("optional-images") // Request-only, excluded by message serialization.
        }
        return Base64.getEncoder().encodeToString(hash.digest())
    }
}

@Serializable
data class CacheHits(val hits: Long, val input: Long) {
    val fraction: Double get() = hits.toDouble() / input
}

@Serializable
data class ConversationCache(val last: CacheHits?, val total: CacheHits)

data class ConversationUsage(val lastInput: Int? = null, val cache: ConversationCache? = null)

/** Historical receipts are independent of whether the next send can use them as a baseline. */
fun conversationUsage(history: List<AgentMessage>): ConversationUsage {
    var lastInput: Int? = null
    var last: CacheHits? = null
    var hits = 0L
    var input = 0L
    for (message in history) {
        if (message.role != MessageRole.ASSISTANT || message.isStreaming || message.isError ||
            DeliverResponseProtocol.isPreludeCall(message)) continue
        val usage = message.usage
        val size = usage?.promptTokens ?: 0
        if (size > 0) lastInput = size
        last = usage?.cachedPromptTokens?.takeIf { size > 0 && it in 0..size }?.let { CacheHits(it.toLong(), size.toLong()) }
        if (last != null) {
            hits += last.hits
            input += last.input
        }
    }
    return ConversationUsage(lastInput, if (input > 0L) ConversationCache(last, CacheHits(hits, input)) else null)
}
