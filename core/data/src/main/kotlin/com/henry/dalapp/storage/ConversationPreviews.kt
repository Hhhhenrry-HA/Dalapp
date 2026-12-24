package com.henry.dalapp.storage

import androidx.room.withTransaction
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.CHAT_PREVIEW_CODE_POINTS
import com.henry.dalapp.agent.CHAT_PREVIEW_SQL_WHITESPACE
import com.henry.dalapp.agent.ChatPreview
import com.henry.dalapp.agent.ChatPreviewSelection
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.GENERATE_SPEECH_TOOL
import com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME
import com.henry.dalapp.agent.PRESENT_TOOL_NAME
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.agent.deliveredChatPreview
import com.henry.dalapp.agent.messagePreview
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.host.privateChatToolProduct
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.ByteArrayOutputStream

// No JSON1 dependency: the Android SQLite bundled with older supported devices may not have it.
internal const val PREVIEW_TEXT = "ltrim(m.content, $CHAT_PREVIEW_SQL_WHITESPACE)"
private const val LOCAL_VISIBLE = "($PREVIEW_TEXT<>'' OR m.attachmentsJson<>'[]' OR m.expressionJson IS NOT NULL)"

internal const val LOCAL_PLAIN_HEADS = """
    WITH plain AS (SELECT m.conversationId AS owner, MAX(m.position) AS headPosition,
        MAX(CASE WHEN m.role='ASSISTANT' THEN m.position ELSE -1 END) AS incomingPosition,
        SUM(CASE WHEN m.role='ASSISTANT' THEN 1 ELSE 0 END) AS incoming
        FROM local_assistants a JOIN messages m ON m.conversationId=a.conversationId
        WHERE m.isError=0 AND m.delegationSourceJson IS NULL
          AND (m.role='USER' OR (m.role='ASSISTANT' AND m.toolCallsJson='[]'))
          AND $LOCAL_VISIBLE
        GROUP BY m.conversationId)
    SELECT p.owner, m.id, m.createdAt, CASE WHEN m.expressionJson IS NULL THEN substr($PREVIEW_TEXT,1,$CHAT_PREVIEW_CODE_POINTS) ELSE '' END AS text,
         m.expressionJson, CASE WHEN m.expressionJson IS NULL THEN 0 ELSE length(CAST(m.content AS BLOB)) END AS contentBytes,
        CASE WHEN m.expressionJson IS NULL AND $PREVIEW_TEXT='' THEN length(CAST(m.attachmentsJson AS BLOB)) ELSE 0 END AS attachmentsBytes,
        p.headPosition, p.incomingPosition, p.incoming, i.id AS incomingId
    FROM plain p JOIN messages m ON m.conversationId=p.owner AND m.position=p.headPosition
    LEFT JOIN messages i ON i.conversationId=p.owner AND i.position=p.incomingPosition
"""

private const val PREVIEW_JSON_CHUNK = 128 * 1024

internal const val LOCAL_DELIVERY_PAGE = """
    SELECT m.conversationId AS owner, m.position, m.id, length(CAST(m.toolCallsJson AS BLOB)) AS callsBytes,
        substr(CAST(m.toolCallsJson AS BLOB),1,$PREVIEW_JSON_CHUNK) AS firstChunk
    FROM local_assistants a JOIN messages m ON m.conversationId=a.conversationId
    WHERE m.role='ASSISTANT' AND m.isError=0 AND m.delegationSourceJson IS NULL
      AND (instr(m.toolCallsJson, '"name":"${DeliverResponseProtocol.DELIVER_RESPONSE_TOOL}"')>0
           OR instr(m.toolCallsJson, '"name":"$IMAGE_GENERATE_TOOL_NAME"')>0
           OR instr(m.toolCallsJson, '"name":"$GENERATE_SPEECH_TOOL"')>0
           OR instr(m.toolCallsJson, '"name":"$PRESENT_TOOL_NAME"')>0)
      AND (m.conversationId>:owner OR (m.conversationId=:owner AND m.position>:position))
    ORDER BY m.conversationId,m.position LIMIT 32
"""

internal const val LOCAL_DELIVERY_RECEIPTS = """
    SELECT a.id AS batchId, r.id, r.createdAt, r.position, r.toolCallId, r.toolStatus, r.toolName,
        (r.isError OR r.delegationSourceJson IS NOT NULL) AS excluded,
        CASE WHEN r.toolStatus='SUCCEEDED' AND r.toolName IN ('$IMAGE_GENERATE_TOOL_NAME','$GENERATE_SPEECH_TOOL')
            THEN length(CAST(r.attachmentsJson AS BLOB)) ELSE 0 END AS attachmentsBytes,
        CASE WHEN r.toolStatus='SUCCEEDED' AND r.toolName='$PRESENT_TOOL_NAME'
            THEN length(CAST(r.content AS BLOB)) ELSE 0 END AS contentBytes
    FROM messages a JOIN messages r ON r.conversationId=a.conversationId
    WHERE a.id IN (:ids) AND r.role='TOOL' AND r.position>a.position
      AND r.position<COALESCE((SELECT MIN(b.position) FROM messages b
          WHERE b.conversationId=a.conversationId AND b.position>a.position
            AND b.role IN ('USER','ASSISTANT','CHECKPOINT')),9223372036854775807)
    ORDER BY a.id,r.position
"""

data class LocalPlainPreview(val owner: String, val id: String, val createdAt: Long, val text: String,
    val attachmentsBytes: Int, val headPosition: Long, val incomingPosition: Long, val incoming: Int, val incomingId: String?,
    val expressionJson: String?, val contentBytes: Int)

data class LocalDeliveryPreview(val owner: String, val position: Long, val id: String, val callsBytes: Int,
    val firstChunk: ByteArray)

data class LocalDeliveryReceipt(val batchId: String, val id: String, val createdAt: Long, val position: Long,
    val toolCallId: String?, val toolStatus: String?, val toolName: String?, val excluded: Boolean,
    val attachmentsBytes: Int, val contentBytes: Int,
) {
    fun message() = AgentMessage(id = id, role = MessageRole.TOOL, createdAt = createdAt, isError = excluded,
        toolCallId = toolCallId, toolName = toolName, toolStatus = toolStatus?.let(ToolOutcomeStatus::valueOf))
}

internal fun DalappDatabase.localChatPreviews(): Flow<Map<String, ChatPreview>> =
    conversationDao().observePrivatePreviewInvalidation().map {
        // Room invalidates writes to the observed tables, including a same-count edit or restore.
        withTransaction { conversationDao().readPrivatePreviews() }
    }.distinctUntilChanged()

private suspend fun ConversationDao.readPrivatePreviews(): Map<String, ChatPreview> {
    val owners = plainPreviewHeads().associate { row ->
        val file = if (row.attachmentsBytes > 0) {
            val json = readPreviewJson(row.attachmentsBytes) { start, len -> previewAttachmentChunk(row.id, start, len) }
            AgentJson.decodeFromString<List<MessageAttachment>>(json).firstOrNull()
        } else null
        val layout = row.expressionJson?.let { AgentJson.decodeFromString<ReplyLayout>(it) }
        val text = if (row.contentBytes == 0) row.text else
            readPreviewJson(row.contentBytes) { start, len -> previewContentChunk(row.id, start, len) }
        val body = messagePreview(text, file, layout = layout)
        val head = body?.let { ChatPreview(row.id, row.createdAt, it.second, it.first, 0) }
        row.owner to ChatPreviewSelection(head, row.headPosition, row.incomingPosition, row.incomingId, row.incoming)
    }.toMutableMap()
    var owner = ""
    var position = -1L
    while (true) {
        val page = previewDeliveryPage(owner, position)
        if (page.isEmpty()) break
        val receipts = previewDeliveryReceipts(page.map { it.id }).groupBy { it.batchId }
        for (row in page) {
            val batchReceipts = receipts[row.id] ?: continue
            if (batchReceipts.none { it.toolStatus == ToolOutcomeStatus.SUCCEEDED.name }) continue
            val json = readPreviewJson(row.callsBytes, row.firstChunk) { start, len -> previewCallsChunk(row.id, start, len) }
            val batch = AgentMessage(id = row.id, role = MessageRole.ASSISTANT, toolCalls = AgentJson.decodeFromString<List<ToolCall>>(json))
            val messages = batchReceipts.map { it.message() }
            val delivered = deliveredChatPreview(batch, messages)
            if (delivered != null) {
                val (at, text) = delivered
                owners.getOrPut(row.owner) { ChatPreviewSelection(null, -1, -1, null, 0) }
                    .receive(row.position, row.id, at, com.henry.dalapp.agent.PreviewKind.TEXT, text)
            }
            val receiptsById = batchReceipts.associateBy { it.id }
            val matched = ToolReceipts(listOf(batch) + messages)[batch.id]
            for (call in batch.toolCalls) {
                val receipt = matched[call.id]?.takeIf { it.toolName == call.name && !it.isError &&
                    it.toolStatus == ToolOutcomeStatus.SUCCEEDED } ?: continue
                val ref = receiptsById.getValue(receipt.id)
                if (ref.attachmentsBytes == 0 && ref.contentBytes == 0) continue
                val files = if (ref.attachmentsBytes == 0) emptyList() else {
                    val raw = readPreviewJson(ref.attachmentsBytes) { start, len -> previewAttachmentChunk(receipt.id, start, len) }
                    AgentJson.decodeFromString<List<MessageAttachment>>(raw)
                }
                val content = if (ref.contentBytes == 0) "" else
                    readPreviewJson(ref.contentBytes) { start, len -> previewContentChunk(receipt.id, start, len) }
                val (kind, text) = privateChatToolProduct(receipt.copy(attachments = files, content = content),
                    EnvironmentKind.LOCAL_WORKSPACE) ?: continue
                owners.getOrPut(row.owner) { ChatPreviewSelection(null, -1, -1, null, 0) }
                    .receive(ref.position, receipt.id, receipt.createdAt, kind, text)
            }
        }
        owner = page.last().owner
        position = page.last().position
    }
    return buildMap { for ((id, selection) in owners) selection.preview()?.let { put(id, it) } }
}

/** Preserve exact serialized bytes without depending on CursorWindow's maximum row size. */
internal suspend inline fun readPreviewJson(size: Int, first: ByteArray? = null, read: (Int, Int) -> ByteArray): String {
    val start = first ?: read(1, minOf(size, PREVIEW_JSON_CHUNK))
    if (start.size == size) return start.decodeToString()
    val out = ByteArrayOutputStream(size)
    out.write(start)
    var offset = start.size
    while (offset < size) {
        val chunk = read(offset + 1, minOf(PREVIEW_JSON_CHUNK, size - offset))
        check(chunk.isNotEmpty())
        out.write(chunk)
        offset += chunk.size
    }
    return out.toByteArray().decodeToString()
}
