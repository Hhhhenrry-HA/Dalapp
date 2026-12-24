package com.henry.dalapp.storage

import androidx.room.Embedded
import androidx.room.withTransaction
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.searchableReplyExcerpt
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.deliveredChatText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val HIT_LIMIT = 40

data class MessageSearchCandidate(@Embedded val hit: MessageSearchHit, val callsBytes: Int,
    val expressionJson: String?, val attachmentsBytes: Int)

internal suspend fun findConversationMessages(db: DalappDatabase, query: String, ownerId: String?): List<MessageSearchHit> {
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
                    cursor?.createdAt, cursor?.messageId, HIT_LIMIT, ownerId)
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
    val ids = candidates.filter { it.callsBytes > 0 }.map { it.hit.messageId }
    val receipts = if (ids.isEmpty()) emptyMap() else previewDeliveryReceipts(ids).groupBy({ it.batchId }, { it.message() })
    for ((hit, bytes, expressionJson, attachmentsBytes) in candidates) {
        currentCoroutineContext().ensureActive()
        val readable = if (bytes == 0) {
            if (expressionJson == null && attachmentsBytes == 0) hit.content.takeIf { it.contains(text, ignoreCase = true) }
            else {
                val layout = expressionJson?.let { AgentJson.decodeFromString<ReplyLayout>(it) }
                val attachments = if (attachmentsBytes == 0) emptyList() else {
                    val json = readPreviewJson(attachmentsBytes) { start, len -> previewAttachmentChunk(hit.messageId, start, len) }
                    AgentJson.decodeFromString<List<MessageAttachment>>(json)
                }
                AgentMessage(id = hit.messageId, role = MessageRole.ASSISTANT, content = hit.content,
                    expression = layout, attachments = attachments).searchableReplyExcerpt(text)
            }
        } else {
            val results = receipts[hit.messageId] ?: continue
            val raw = readPreviewJson(bytes) { start, len -> previewCallsChunk(hit.messageId, start, len) }
            val batch = AgentMessage(id = hit.messageId, role = MessageRole.ASSISTANT,
                toolCalls = AgentJson.decodeFromString<List<ToolCall>>(raw))
            deliveredChatText(batch, results)?.second?.takeIf { it.contains(text, ignoreCase = true) }
        } ?: continue
        hits.add(hit.copy(content = readable))
        if (hits.size == HIT_LIMIT) break
    }
}
