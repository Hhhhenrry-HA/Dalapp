package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.math.ceil

/**
 * 历史投影与上下文估算：
 * - 从最后一个 CHECKPOINT 开始切片；
 * - 忽略本地 NOTICE 与没有内容也没有工具调用的空助手占位；
 * - 同一批次缺失真实回执的工具调用，仅在送模投影时补齐 unconfirmed 占位，不污染持久化历史；
 * - 跨批次重用的 toolCallId 互相隔离，后批次的回执绝不会误配给前批次中断调用。
 */
object HistoryProjector {

    val UNCONFIRMED_TOOL_RESULT_JSON: String = buildJsonObject {
        put("status", JsonPrimitive("unconfirmed"))
        put("message", JsonPrimitive("No result was received for this tool call."))
    }.toString()

    fun activeSlice(messages: List<AgentMessage>): List<AgentMessage> {
        val lastCheckpointIdx = messages.indexOfLast { it.role == MessageRole.CHECKPOINT }
        return if (lastCheckpointIdx >= 0) {
            messages.subList(lastCheckpointIdx, messages.size)
        } else {
            messages
        }
    }

    fun projectForModel(messages: List<AgentMessage>): List<AgentMessage> {
        val slice = activeSlice(messages)
        val result = ArrayList<AgentMessage>(slice.size)
        val pendingCalls = LinkedHashMap<String, ToolCall>()

        fun closeOpenBatch() {
            if (pendingCalls.isEmpty()) return
            for (call in pendingCalls.values) {
                result.add(
                    AgentMessage(
                        id = "replay-unconfirmed-${call.id}",
                        role = MessageRole.TOOL,
                        content = UNCONFIRMED_TOOL_RESULT_JSON,
                        toolCallId = call.id,
                        toolName = call.name,
                        toolStatus = ToolOutcomeStatus.UNCONFIRMED,
                    ),
                )
            }
            pendingCalls.clear()
        }

        for (message in slice) {
            when (message.role) {
                MessageRole.NOTICE -> continue
                MessageRole.CHECKPOINT -> {
                    closeOpenBatch()
                    result.add(
                        AgentMessage(
                            id = message.id,
                            role = MessageRole.USER,
                            content = "[历史上下文摘要]\n${message.content}",
                        ),
                    )
                }

                MessageRole.ASSISTANT -> {
                    if (message.toolCalls.isEmpty() && !message.hasVisibleText()) {
                        continue
                    }
                    closeOpenBatch()
                    if (message.toolCalls.isNotEmpty()) {
                        for (call in message.toolCalls) {
                            pendingCalls[call.id] = call
                        }
                    }
                    result.add(message)
                }

                MessageRole.TOOL -> {
                    val callId = message.toolCallId
                    if (callId != null && pendingCalls.containsKey(callId)) {
                        pendingCalls.remove(callId)
                        result.add(message)
                    }
                }

                MessageRole.USER -> {
                    closeOpenBatch()
                    result.add(message)
                }
            }
        }
        closeOpenBatch()
        return result
    }

    /**
     * 估算当前活跃上下文占用 token 数：
     * - 优先取最后一条带 usage 的助手回复（且晚于最后检查点）的真实 prompt + completion，
     *   再叠加其后新增消息的保守估算；
     * - 若尚无真实 usage，按中英文混合经验值保守估算。
     */
    fun estimateContextTokens(messages: List<AgentMessage>, systemPrompt: String = ""): Int {
        val slice = activeSlice(messages)
        if (slice.isEmpty()) return 0

        val lastUsageIdx = slice.indexOfLast {
            it.role == MessageRole.ASSISTANT && it.usage != null && it.usage.totalTokens > 0
        }
        if (lastUsageIdx >= 0) {
            val base = slice[lastUsageIdx].usage!!.totalTokens
            val tail = slice.subList(lastUsageIdx + 1, slice.size)
            return base + tail.sumOf(::estimateMessageTokens)
        }

        val systemTokens = estimateTextTokens(systemPrompt)
        val bodyTokens = projectForModel(slice).sumOf(::estimateMessageTokens)
        return systemTokens + bodyTokens
    }

    fun estimateMessageTokens(message: AgentMessage): Int {
        var chars = message.content.length
        for (thought in message.thoughts) chars += thought.text.length / 2
        for (call in message.toolCalls) chars += call.name.length + call.argumentsJson.length
        return 6 + estimateTextTokensFromChars(chars)
    }

    fun estimateTextTokens(text: String): Int {
        if (text.isBlank()) return 0
        var weighted = 0.0
        for (ch in text) {
            weighted += if (ch.code > 0x7F) 0.65 else 0.28
        }
        return ceil(weighted).toInt().coerceAtLeast(1)
    }

    private fun estimateTextTokensFromChars(chars: Int): Int {
        if (chars <= 0) return 0
        return ceil(chars * 0.42).toInt().coerceAtLeast(1)
    }
}
