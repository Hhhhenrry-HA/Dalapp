package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.CHAT_PREVIEW_CODE_POINTS
import com.henry.dalapp.agent.CHAT_PREVIEW_SQL_WHITESPACE
import com.henry.dalapp.agent.ChatPreview
import com.henry.dalapp.agent.ChatPreviewSelection
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.GENERATE_SPEECH_TOOL
import com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME
import com.henry.dalapp.agent.PRESENT_TOOL_NAME
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.host.privateChatToolProduct
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.deliveredChatPreview
import com.henry.dalapp.agent.messagePreview
import com.henry.dalapp.host.HostTaskReceipt
import com.henry.dalapp.host.HostWire
import java.sql.Connection

private const val PLAIN_ROLE = "json_extract(m.body,'$.role')"
private const val RECEIPT_NAME = "json_extract(r.body,'$.toolName')"
private const val RECEIPT_STATUS = "json_extract(r.body,'$.toolStatus')"
private const val PRODUCT_TOOLS = "'$IMAGE_GENERATE_TOOL_NAME','$GENERATE_SPEECH_TOOL','$PRESENT_TOOL_NAME'"
private const val PLAIN_TEXT = "ltrim(coalesce(json_extract(m.body,'$.content'),''), $CHAT_PREVIEW_SQL_WHITESPACE)"

private const val PLAIN_LAYOUT = "json_extract(m.body,'$.expression')"
private const val PLAIN_VISIBLE = "($PLAIN_TEXT<>'' OR coalesce(json_array_length(m.body,'$.attachments'),0)>0 OR $PLAIN_LAYOUT IS NOT NULL)"

/** Only the live private journal. Returned draft streams, archived branches, groups, tasks and peer journals are not sources. */
internal fun Connection.privateChatPreviews(): Map<String, ChatPreview> {
    val owners = query("""
        WITH plain AS (SELECT m.owner, MAX(m.seq) AS head,
            MAX(CASE WHEN $PLAIN_ROLE='ASSISTANT' THEN m.seq ELSE 0 END) AS received,
            SUM(CASE WHEN $PLAIN_ROLE='ASSISTANT' THEN 1 ELSE 0 END) AS incoming
            FROM assistants a JOIN messages m ON m.owner=a.id AND m.journal=''
            WHERE a.profile IS NOT NULL AND m.handoff IS NULL
              AND coalesce(json_extract(m.body,'$.isError'),0)=0 AND coalesce(json_extract(m.body,'$.isStreaming'),0)=0
              AND json_extract(m.body,'$.delegationSource') IS NULL
              AND ($PLAIN_ROLE='USER' OR ($PLAIN_ROLE='ASSISTANT' AND coalesce(json_array_length(m.body,'$.toolCalls'),0)=0))
              AND $PLAIN_VISIBLE
            GROUP BY m.owner)
        SELECT p.owner,m.id,json_extract(m.body,'$.createdAt'),
            CASE WHEN $PLAIN_LAYOUT IS NULL THEN substr($PLAIN_TEXT,1,$CHAT_PREVIEW_CODE_POINTS)
                 ELSE coalesce(json_extract(m.body,'$.content'),'') END,
            CASE WHEN $PLAIN_LAYOUT IS NULL AND $PLAIN_TEXT='' THEN json_extract(m.body,'$.attachments[0]') END,
            p.head,p.received,p.incoming,i.id,$PLAIN_LAYOUT
        FROM plain p JOIN messages m ON m.owner=p.owner AND m.journal='' AND m.seq=p.head
        LEFT JOIN messages i ON i.owner=p.owner AND i.journal='' AND i.seq=p.received
    """) { row ->
        val file = row.getString(5)?.let { HostWire.json.decodeFromString<MessageAttachment>(it) }
        val layout = row.getString(10)?.let { HostWire.json.decodeFromString<ReplyLayout>(it) }
        val head = messagePreview(row.getString(4), file, layout = layout)
            ?.let { ChatPreview(row.getString(2), row.getLong(3), it.second, it.first, 0) }
        row.getString(1) to ChatPreviewSelection(head, row.getLong(6), row.getLong(7), row.getString(9), row.getInt(8))
    }.toMap().toMutableMap()
    // Page only delivery batches, with the minimum columns needed to bind a successful receipt.
    var owner = ""
    var position = 0L
    while (true) {
        val page = query("""
            SELECT m.owner,m.seq,m.id,json_extract(m.body,'$.toolCalls')
            FROM assistants a JOIN messages m ON m.owner=a.id AND m.journal=''
            WHERE a.profile IS NOT NULL AND $PLAIN_ROLE='ASSISTANT' AND m.handoff IS NULL
              AND coalesce(json_extract(m.body,'$.isError'),0)=0 AND coalesce(json_extract(m.body,'$.isStreaming'),0)=0
              AND json_extract(m.body,'$.delegationSource') IS NULL
              AND EXISTS (SELECT 1 FROM json_each(m.body,'$.toolCalls') c WHERE json_extract(c.value,'$.name') IN (?,$PRODUCT_TOOLS))
              AND (m.owner>? OR (m.owner=? AND m.seq>?))
            ORDER BY m.owner,m.seq LIMIT 32
        """, DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, owner, owner, position) {
            DeliveryBatch(it.getString(1), it.getLong(2), it.getString(3), it.getString(4))
        }
        if (page.isEmpty()) break
        val values = page.joinToString(",") { "(?,?,?)" }
        val bindings = page.flatMap { listOf<Any>(it.owner, it.seq, it.id) }.toTypedArray()
        val receipts = query("""
            WITH batches(owner,seq,id) AS (VALUES $values)
            SELECT a.owner,a.id,r.id,json_extract(r.body,'$.toolCallId'),$RECEIPT_STATUS,json_extract(r.body,'$.createdAt'), r.seq,
                 $RECEIPT_NAME,
                 (coalesce(json_extract(r.body,'$.isError'),0)<>0 OR coalesce(json_extract(r.body,'$.isStreaming'),0)<>0
                    OR json_extract(r.body,'$.delegationSource') IS NOT NULL OR r.handoff IS NOT NULL),
                 CASE WHEN $RECEIPT_STATUS='SUCCEEDED' AND $RECEIPT_NAME IN ('$IMAGE_GENERATE_TOOL_NAME','$GENERATE_SPEECH_TOOL')
                    THEN json_extract(r.body,'$.attachments') END,
                 CASE WHEN $RECEIPT_STATUS='SUCCEEDED' AND $RECEIPT_NAME='$PRESENT_TOOL_NAME'
                    THEN json_extract(r.body,'$.content') END
            FROM batches a JOIN messages r ON r.owner=a.owner AND r.journal=''
            WHERE r.seq>a.seq AND json_extract(r.body,'$.role')='TOOL'
              AND r.seq<coalesce((SELECT min(b.seq) FROM messages b WHERE b.owner=a.owner AND b.journal='' AND b.seq>a.seq
                    AND json_extract(b.body,'$.role') IN ('USER','ASSISTANT','CHECKPOINT')),9223372036854775807)
            ORDER BY a.owner,a.id,r.seq
        """, *bindings) {
            (it.getString(1) to it.getString(2)) to DeliveryReceipt(it.getLong(7), AgentMessage(id = it.getString(3), role = MessageRole.TOOL,
                toolCallId = it.getString(4), toolStatus = it.getString(5)?.let(ToolOutcomeStatus::valueOf), createdAt = it.getLong(6),
                 toolName = it.getString(8), isError = it.getBoolean(9)), it.getString(10), it.getString(11))
        }.groupBy({ it.first }, { it.second })
        for (row in page) {
            val received = receipts[row.owner to row.id] ?: continue
            val batch = AgentMessage(id = row.id, role = MessageRole.ASSISTANT, toolCalls = HostWire.json.decodeFromString<List<ToolCall>>(row.calls))
            val messages = received.map { it.message }
            val delivered = deliveredChatPreview(batch, messages)
            if (delivered != null) {
                val (at, text) = delivered
                owners.getOrPut(row.owner) { ChatPreviewSelection(null, 0, 0, null, 0) }
                    .receive(row.seq, row.id, at, com.henry.dalapp.agent.PreviewKind.TEXT, text)
            }
            val receiptsById = received.associateBy { it.message.id }
            val matched = ToolReceipts(listOf(batch) + messages)[batch.id]
            for (call in batch.toolCalls) {
                val receipt = matched[call.id]?.takeIf { it.toolName == call.name && !it.isError &&
                    it.toolStatus == ToolOutcomeStatus.SUCCEEDED } ?: continue
                val ref = receiptsById.getValue(receipt.id)
                if (ref.attachments == null && ref.content == null) continue
                val files = ref.attachments?.let { HostWire.json.decodeFromString<List<MessageAttachment>>(it) }.orEmpty()
                val (kind, text) = privateChatToolProduct(receipt.copy(attachments = files, content = ref.content.orEmpty()),
                    EnvironmentKind.SERVER_WORKSPACE) ?: continue
                owners.getOrPut(row.owner) { ChatPreviewSelection(null, 0, 0, null, 0) }
                    .receive(ref.seq, receipt.id, receipt.createdAt, kind, text)
            }
        }
        owner = page.last().owner
        position = page.last().seq
    }
    return buildMap { for ((id, selection) in owners) selection.preview()?.let { put(id, it) } }
}

private data class DeliveryBatch(val owner: String, val seq: Long, val id: String, val calls: String)

private data class DeliveryReceipt(val seq: Long, val message: AgentMessage, val attachments: String?, val content: String?)

internal fun Connection.latestScheduledReceipts(): Map<String, HostTaskReceipt> = query("""
    SELECT a.id,r.id,json_extract(r.state,'$.taskId'),json_extract(r.state,'$.taskTitle'),
        json_extract(r.state,'$.status'),json_extract(r.state,'$.startedAt')
    FROM assistants a JOIN runs r ON r.owner=a.id AND r.id=(
        SELECT c.id FROM runs c JOIN tasks t ON t.owner=c.owner AND t.id=json_extract(c.state,'$.taskId')
        WHERE c.owner=a.id AND c.active=0 AND t.spec IS NOT NULL AND c.sender IS NULL
          AND c.id=json_extract(c.state,'$.id') AND c.id IN (SELECT m.journal FROM messages m WHERE m.owner=c.owner AND m.id=c.question)
          AND json_extract(c.state,'$.taskId')<>'' AND json_extract(c.state,'$.startedAt')>0
          AND json_extract(c.state,'$.status') IN ('SUCCEEDED','FAILED','STOPPED','INTERRUPTED')
        ORDER BY json_extract(c.state,'$.startedAt') DESC,c.id DESC LIMIT 1)
    WHERE a.profile IS NOT NULL
""") { row ->
    row.getString(1) to HostTaskReceipt(row.getString(2), row.getString(3), row.getString(4).orEmpty(), row.getString(5), row.getLong(6))
}.toMap()
