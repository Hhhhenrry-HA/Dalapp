package com.henry.dalapp.integration

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolReceipts

internal sealed interface QuickAssistantReply {
    data object Waiting : QuickAssistantReply
    data object Unavailable : QuickAssistantReply
    data class Text(val value: String) : QuickAssistantReply
}

/** Only project user-visible text belonging to the exact question sent by this panel. */
internal fun quickAssistantReply(history: List<AgentMessage>, questionId: String): QuickAssistantReply {
    val anchor = history.indexOfFirst { it.id == questionId && it.role == MessageRole.USER }
    if (anchor == -1) return QuickAssistantReply.Waiting
    val later = history.subList(anchor + 1, history.size)
    val turn = later.takeWhile { it.role != MessageRole.USER }
    val receipts = ToolReceipts(turn)
    val answer = turn.asReversed().firstNotNullOfOrNull { message ->
        if (message.role != MessageRole.ASSISTANT || message.isStreaming || message.isError) null
        else if (message.toolCalls.isNotEmpty()) DeliverResponseProtocol.deliveredBodyOrNull(message, receipts)
        else message.content.takeIf { it.isNotBlank() }
    }
    if (!answer.isNullOrBlank()) return QuickAssistantReply.Text(answer)
    return if (later.size != turn.size || turn.any {
        it.role == MessageRole.NOTICE || it.isError ||
            (it.role == MessageRole.ASSISTANT && it.toolCalls.isEmpty() && it.attachments.isNotEmpty() && !it.isStreaming)
    }) QuickAssistantReply.Unavailable else QuickAssistantReply.Waiting
}
