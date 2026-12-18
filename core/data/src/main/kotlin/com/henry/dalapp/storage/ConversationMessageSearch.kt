package com.henry.dalapp.storage

import androidx.room.Embedded
import androidx.room.withTransaction
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolReceipts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val HIT_LIMIT = 40

data class MessageSearchCandidate(@Embedded val hit: MessageSearchHit, val toolCallsJson: String)

data class MessageSearchNeighbor(
    val assistantId: String,
    val id: String,
    val position: Int,
    val role: String,
    val content: String,
    val toolCallsJson: String,
    val toolCallId: String?,
    val toolName: String?,
    val toolStatus: String?,
) {
    fun toMessage() = AgentMessage(
        id = id, role = MessageRole.entries.firstOrNull { it.name == role } ?: MessageRole.USER,
        content = content, toolCalls = decodeCalls(toolCallsJson), toolCallId = toolCallId, toolName = toolName,
        toolStatus = ToolOutcomeStatus.entries.firstOrNull { it.name == toolStatus },
    )
}

private fun decodeCalls(raw: String): List<ToolCall> = try {
    if (raw == "[]") emptyList() else AgentJson.decodeFromString<List<ToolCall>>(raw)
} catch (_: IllegalArgumentException) {
    emptyList()
}

internal suspend fun findConversationMessages(db: DalappDatabase, query: String): List<MessageSearchHit> {
    val text = query.trim()
    if (text.isEmpty()) return emptyList()
    val like = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    val dao = db.conversationDao()
    return withContext(Dispatchers.Default) {
        val hits = ArrayList<MessageSearchHit>(HIT_LIMIT)
        var cursor: MessageSearchHit? = null
        while (hits.size < HIT_LIMIT) {
            currentCoroutineContext().ensureActive()
            // Keep only one candidate page and its relevant neighbors in a single read snapshot.
            val page = db.withTransaction {
                val candidates = dao.searchMessagePage(like, DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
                    cursor?.createdAt, cursor?.messageId, HIT_LIMIT)
                dao.collectMatches(candidates, text, hits)
                candidates
            }
            if (page.size < HIT_LIMIT) break
            cursor = page.last().hit
        }
        hits
    }
}

private suspend fun ConversationDao.collectMatches(
    candidates: List<MessageSearchCandidate>, text: String, hits: MutableList<MessageSearchHit>,
) {
    val assistants = candidates.filter { it.hit.role == MessageRole.ASSISTANT.name }.associate { (hit, raw) ->
        hit.messageId to AgentMessage(id = hit.messageId, role = MessageRole.ASSISTANT, content = hit.content, toolCalls = decodeCalls(raw))
    }
    val preludeIds = assistants.filterValues {
        when (it.toolCalls.singleOrNull()?.name) {
            DeliverResponseProtocol.READ_REQUIREMENTS_TOOL, DeliverResponseProtocol.REQUEST_APPROVAL_TOOL -> true
            else -> false
        }
    }.keys.toList()
    val deliveryIds = assistants.filterValues { msg ->
        msg.toolCalls.any { it.name == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL }
    }.keys.toList()
    val neighbors = if (preludeIds.isEmpty()) emptyMap() else searchPreludeNeighbors(preludeIds).groupBy { it.assistantId }
    val receipts = if (deliveryIds.isEmpty()) emptyMap() else searchDeliveryReceipts(deliveryIds).groupBy { it.assistantId }
    for ((hit, _) in candidates) {
        currentCoroutineContext().ensureActive()
        val assistant = assistants[hit.messageId]
        val nearby = neighbors[hit.messageId]
        if (assistant != null && nearby != null) {
            val rows = nearby.map { it.position to it.toMessage() } + (hit.position to assistant)
            val history = rows.sortedBy { it.first }.map { it.second }
            if (DeliverResponseProtocol.findPreludeContaining(history, hit.messageId) != null) continue
        }
        val batch = receipts[hit.messageId]
        val readable = if (assistant != null && batch != null) {
            val paired = ToolReceipts(listOf(assistant) + batch.map { it.toMessage() })
            DeliverResponseProtocol.readableText(assistant, paired)
        } else hit.content
        if (readable.contains(text, ignoreCase = true)) hits.add(hit.copy(content = readable))
        if (hits.size == HIT_LIMIT) break
    }
}
