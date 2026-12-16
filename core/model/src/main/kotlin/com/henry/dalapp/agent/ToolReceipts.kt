package com.henry.dalapp.agent

/** Tool IDs may repeat. A receipt belongs only to the assistant turn that opened its batch. */
class ToolReceipts(history: List<AgentMessage>) {
    private val byMessage = mutableMapOf<String, MutableMap<String, AgentMessage>>()
    private val attached = mutableSetOf<String>()
    val latestBatchId: String?

    init {
        var batch: AgentMessage? = null
        for (row in history) {
            when (row.role) {
                MessageRole.ASSISTANT -> batch = row.takeIf { it.toolCalls.isNotEmpty() }
                MessageRole.USER, MessageRole.CHECKPOINT -> batch = null
                MessageRole.NOTICE -> Unit
                MessageRole.TOOL -> {
                    val parent = batch ?: continue
                    val key = row.toolCallId ?: continue
                    val call = parent.toolCalls.firstOrNull { it.id == key || it.providerId == key } ?: continue
                    val receipts = byMessage.getOrPut(parent.id) { mutableMapOf() }
                    if (call.id !in receipts) {
                        receipts[call.id] = row
                        attached += row.id
                    }
                }
            }
        }
        latestBatchId = batch?.id
    }

    operator fun get(messageId: String): Map<String, AgentMessage> = byMessage[messageId].orEmpty()
    fun isAttached(row: AgentMessage) = row.id in attached
}
