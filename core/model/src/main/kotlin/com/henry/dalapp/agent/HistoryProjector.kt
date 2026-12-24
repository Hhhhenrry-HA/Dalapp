package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Ordered replies and older media-only replies have model-visible content outside the stored body. */
fun AgentMessage.assistantExpressionTextOrNull(): String? = if (role == MessageRole.ASSISTANT && toolCalls.isEmpty() &&
    (hasExpression || (!hasVisibleText() && attachments.isNotEmpty()))) expressionText() else null

/** The full transcript stays on disk. Only the latest applied checkpoint changes the model view. */
object HistoryProjector {
    private fun unconfirmedResult(call: ToolCall): String = buildJsonObject {
        call.workspace?.receiptFields()?.forEach { (key, value) -> put(key, value) }
        put("status", JsonPrimitive("unconfirmed"))
        put("message", JsonPrimitive("No result was received for this tool call."))
    }.toString()

    fun currentCheckpoint(messages: List<AgentMessage>): AgentMessage? = messages.lastOrNull {
        it.role == MessageRole.CHECKPOINT && it.compaction?.applied == true
    }

    fun isRecord(message: AgentMessage) =
        message.role != MessageRole.CHECKPOINT && (message.role != MessageRole.NOTICE || message.isDelegationEvent)

    /** A user retained across an in-turn cut is replayed before the intact tool batches that follow the cut. */
    fun activeSlice(messages: List<AgentMessage>, preset: ModelPreset? = null): List<AgentMessage> {
        val checkpoint = currentCheckpoint(messages) ?: return messages.filter(::isRecord)
        val index = messages.indexOfLast { it === checkpoint }
        val prior = messages.subList(0, index).filter(::isRecord)
        val record = checkNotNull(checkpoint.compaction)
        val end = record.archivedThrough
        if (end !in 0..prior.size) return messages.filter(::isRecord)
        return buildList {
            add(checkpoint)
            if (record.pinnedUser) prior.take(end).lastOrNull { it.startsModelTurn }?.let(::add)
            for (i in end until prior.size) add(afterPrefixChange(prior[i], preset))
            for (i in index + 1 until messages.size) if (isRecord(messages[i])) add(messages[i])
        }
    }

    /** Claude signs thinking against the old prefix. DeepSeek Messages requires the complete tool turn. */
    fun afterPrefixChange(message: AgentMessage, preset: ModelPreset?): AgentMessage {
        val payload = message.providerPayloadJson ?: return message
        if (message.role != MessageRole.ASSISTANT || preset?.provider != ProviderType.ANTHROPIC ||
            preset.model.contains("deepseek", ignoreCase = true)) return message
        val obj = runCatching { AgentJson.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return message
        val blocks = obj["anthropicContent"] as? JsonArray ?: return message
        val kept = blocks.filterNot { block ->
            when (((block as? JsonObject)?.get("type") as? JsonPrimitive)?.content) {
                "thinking", "redacted_thinking" -> true
                else -> false
            }
        }
        if (kept.size == blocks.size) return message
        return message.copy(providerPayloadJson = JsonObject(obj + ("anthropicContent" to JsonArray(kept))).toString())
    }

    fun projectForModel(messages: List<AgentMessage>, preset: ModelPreset? = null): List<AgentMessage> {
        val slice = activeSlice(messages, preset)
        val result = ArrayList<AgentMessage>(slice.size)
        var calls = emptyList<ToolCall>()
        var receipts = emptyArray<AgentMessage?>()
        fun closeOpenBatch() {
            // A provider without native call IDs pairs same-name calls by position.
            for ((slot, call) in calls.withIndex()) {
                result.add(receipts[slot] ?: AgentMessage(
                    id = "replay-unconfirmed-${call.id}", role = MessageRole.TOOL,
                    content = unconfirmedResult(call), toolCallId = call.wireId(),
                    toolName = call.name, toolStatus = ToolOutcomeStatus.UNCONFIRMED,
                ))
            }
            calls = emptyList()
            receipts = emptyArray()
        }
        for (message in slice) when (message.role) {
            MessageRole.NOTICE -> if (message.isDelegationEvent) {
                closeOpenBatch()
                result.add(message.projectDelegationEvent())
            }
            MessageRole.CHECKPOINT -> {
                val context = buildList {
                    if (message.content.isNotBlank()) add("[历史上下文摘要]\n${message.content}")
                    message.compaction?.plan?.let { add("[任务计划]\n$it") }
                }.joinToString("\n\n")
                if (context.isNotEmpty()) result.add(AgentMessage(id = message.id, role = MessageRole.USER, content = context))
            }
            MessageRole.ASSISTANT -> {
                if (message.toolCalls.isEmpty() && !message.hasVisibleText() &&
                    message.assistantExpressionTextOrNull().isNullOrBlank()) continue
                closeOpenBatch()
                calls = message.toolCalls
                receipts = arrayOfNulls(calls.size)
                result.add(message)
            }
            MessageRole.TOOL -> {
                val key = message.toolCallId ?: continue
                val slot = calls.indices.firstOrNull { receipts[it] == null && calls[it].wireId() == key }
                    ?: calls.indices.firstOrNull { receipts[it] == null && calls[it].id == key }
                    ?: continue
                val call = calls[slot]
                receipts[slot] = message.copy(toolCallId = call.wireId(), toolName = call.name)
            }
            MessageRole.USER -> {
                closeOpenBatch()
                result.add(message)
            }
        }
        closeOpenBatch()
        return result
    }
}
