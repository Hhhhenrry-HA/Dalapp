package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire

internal data class HostedMessage(val row: AgentMessage, val hasAttachments: Boolean) {
    companion object {
        fun from(row: AgentMessage) = HostedMessage(
            row.copy(attachments = row.attachments.filter { it.isHostedMedia }, providerPayloadJson = null),
            row.attachments.any { !it.isHostedMedia },
        )
    }
}

internal data class HostedChatHead(val assistant: HostAssistant, val draft: HostedMessage?, val changeToken: String)

/** The cursor covers committed rows only. A draft can share its id with the next committed reply. */
internal data class HostedChatPages(
    val history: List<HostedMessage> = emptyList(),
    val first: Long = 0,
    val hasEarlier: Boolean = false,
    val hasLater: Boolean = false,
    val head: HostedChatHead? = null,
) {
    val last: Long get() = if (history.isEmpty()) 0 else first + (history.size - 1)

    fun tailRequest(base: HostRequest, latest: Boolean, subscribe: Boolean): HostRequest = when {
        latest -> base
        subscribe -> base.copy(after = last, changeToken = checkNotNull(head).changeToken, waitMillis = HostWire.MAX_WAIT_MILLIS)
        else -> base.copy(after = last)
    }

    fun acceptTail(reply: HostReply, assistantId: String, latest: Boolean): HostedChatPages {
        reply.checkRange()
        val owner = reply.assistants.single { it.id == assistantId }
        if (!latest && reply.messages.isNotEmpty()) check(reply.firstSequence == last + 1)
        val page = reply.messages.map { HostedMessage.from(it) }
        val replaces = latest || history.isEmpty()
        val nextHead = if (reply.hasLater) head else HostedChatHead(
            owner, reply.draft?.let { HostedMessage.from(it) }, reply.changeToken.also { check(it.isNotEmpty()) },
        )
        return copy(
            history = if (replaces) page else if (page.isEmpty()) history else history + page,
            first = if (replaces) reply.firstSequence else first,
            hasEarlier = if (replaces) reply.hasEarlier else hasEarlier,
            hasLater = reply.hasLater,
            head = nextHead,
        )
    }

    fun prepend(reply: HostReply): HostedChatPages {
        reply.checkRange()
        check(hasEarlier && reply.messages.isNotEmpty() && reply.lastSequence == first - 1)
        check(reply.assistants.single().id == head?.assistant?.id)
        return copy(history = reply.messages.map { HostedMessage.from(it) } + history,
            first = reply.firstSequence, hasEarlier = reply.hasEarlier)
    }
}

private fun HostReply.checkRange() {
    if (messages.isEmpty()) check(firstSequence == 0L && lastSequence == 0L && !hasLater)
    else check(firstSequence > 0 && lastSequence >= firstSequence && lastSequence - firstSequence == (messages.size - 1).toLong())
}

/** Only scan the tail committed since the reader's last verified cursor. */
internal fun hostedAutoRead(pages: HostedChatPages, previous: Long, text: (AgentMessage) -> String): Pair<AgentMessage, String>? {
    val newRows = (pages.last - previous).coerceIn(0L, pages.history.size.toLong()).toInt()
    for (entry in pages.history.asReversed().take(newRows)) {
        val row = entry.row
        if (row.role != MessageRole.ASSISTANT || row.isStreaming) continue
        val body = text(row)
        if (body.isNotBlank()) return row to body
    }
    return null
}
