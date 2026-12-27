package com.henry.dalapp.storage

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import kotlinx.serialization.encodeToString
import java.security.MessageDigest
import java.util.UUID

/** No tool parameters, provider payload, thoughts, context, local paths, group or delegation data
 * leave the phone. Retain a position for a hidden row. Attach delivered Markdown at its successful
 * receipt, not the possibly much earlier call; the opener and receipt can cross a page boundary. */
internal fun phoneRows(history: List<AgentMessage>): List<AgentMessage> {
    val receipts = ToolReceipts(history)
    var batch: AgentMessage? = null
    return history.map { row ->
        val visible = !row.isStreaming && !row.privateToTurn && row.delegationSource == null && !row.isDelegationEvent
        val usable = visible && !row.isError && !row.requiresReview
        when (row.role) {
            MessageRole.ASSISTANT -> batch = row.takeIf { usable }
            MessageRole.USER, MessageRole.CHECKPOINT -> batch = null
            else -> Unit
        }
        val hidden = AgentMessage(contentDigest(row.id), MessageRole.NOTICE, createdAt = row.createdAt)
        when {
            !visible -> hidden
            !usable -> hidden.copy(isError = true, content = "这次回复未完成，请在手机上核对。")
            row.role == MessageRole.USER -> hidden.copy(role = row.role, content = row.content)
            row.role == MessageRole.ASSISTANT -> hidden.copy(role = row.role, content = row.writtenText())
            row.role == MessageRole.TOOL && row.toolName == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL -> {
                val opener = batch ?: return@map hidden
                val call = opener.toolCalls.firstOrNull { receipts[opener.id][it.id] === row } ?: return@map hidden
                val body = DeliverResponseProtocol.deliveredBodyOrNull(call, row) ?: return@map hidden
                hidden.copy(role = MessageRole.ASSISTANT, content = body)
            }
            else -> hidden
        }
    }
}

/** Local Room positions can be rewritten by editing, regeneration, clear or restore. Keep only the
 * last prefix digest in RAM. An append extends the same cursor; replacement invalidates old pages.
 * The initial read after a listener restart deliberately starts a new epoch. */
internal class PhoneHistory {
    private var epoch = UUID.randomUUID().toString()
    private var length = 0
    private var digest = ByteArray(0)

    @Synchronized fun observe(rows: List<AgentMessage>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        fun add(row: AgentMessage) {
            hash.update(row.id.encodeToByteArray())
            hash.update(row.role.ordinal.toByte())
            hash.update(if (row.isError) 1.toByte() else 0.toByte())
            hash.update("${row.createdAt}:${row.content.length}:".encodeToByteArray())
            hash.update(row.content.encodeToByteArray())
        }
        if (length != 0) {
            if (length <= rows.size) for (i in 0 until length) add(rows[i])
            if (length > rows.size || !hash.digest().contentEquals(digest)) {
                epoch = UUID.randomUUID().toString()
            } else if (length == rows.size) return epoch
        }
        length = rows.size
        rows.forEach(::add)
        digest = hash.digest()
        return epoch
    }

    fun page(request: HostRequest, owner: HostAssistant, rows: List<AgentMessage>, streaming: AgentMessage?): HostReply {
        val cursor = observe(rows)
        val after = request.after
        val before = request.before
        if (after != null && before != null || request.waitMillis !in 0..HostWire.MAX_WAIT_MILLIS) return HostReply(false, "INVALID")
        if ((after != null || before != null) && request.history?.epoch != cursor ||
            after != null && after !in 0L..rows.size.toLong() || before != null && before !in 2L..rows.size.toLong())
            return HostReply(false, "CURSOR_INVALID")
        val start = after?.toInt() ?: 0
        val end = before?.toInt()?.minus(1) ?: rows.size
        // The return path to a paired window uses a request frame, including a possible live draft.
        var space = com.henry.dalapp.env.DalappRpcLimits.MAX_REQUEST_BYTES - 1024 * 1024
        val page = mutableListOf<AgentMessage>()
        val order = if (after != null) start until end else (end - 1) downTo start
        for (i in order) {
            if (page.size == 80) break
            var row = rows[i]
            val bytes = HostWire.json.encodeToString(row).encodeToByteArray().size
            if (bytes > space) {
                if (page.isNotEmpty()) break
                row = AgentMessage(row.id, MessageRole.NOTICE, content = "消息太长，请在手机上查看。", isError = true, createdAt = row.createdAt)
            }
            page.add(row)
            space -= bytes
        }
        if (after == null) page.reverse()
        val first = if (after != null) start else end - page.size
        val last = first + page.size
        val tail = rows.lastOrNull()?.id.orEmpty()
        val draft = streaming?.takeIf { last == rows.size && before == null && rows.none { row -> row.id == it.id } }
        return HostReply(true, assistants = listOf(owner), messages = page, draft = draft,
            firstSequence = if (page.isEmpty()) 0 else first + 1L, lastSequence = if (page.isEmpty()) 0 else last.toLong(),
            hasEarlier = first > 0, hasLater = last < rows.size, history = HostHistoryReply(cursor, tail = tail),
            changeToken = contentDigest("$cursor:${rows.size}:$tail:" + HostWire.json.encodeToString(owner) + HostWire.json.encodeToString(draft)))
    }
}
