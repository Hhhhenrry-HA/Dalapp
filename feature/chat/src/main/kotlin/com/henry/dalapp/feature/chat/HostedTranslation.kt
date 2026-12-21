package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.host.HOST_TRANSLATE_ACTION
import com.henry.dalapp.host.HostModelGrant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.storage.HostFailure

/** Send only the message address and current server model grant, never transcript content. */
internal suspend fun translateHostedMessage(
    messageId: String,
    modelId: String,
    grant: HostModelGrant,
    exchange: suspend (HostRequest) -> HostReply,
): AgentMessage {
    val reply = exchange(HostRequest(HOST_TRANSLATE_ACTION, itemId = messageId, modelId = modelId, modelGrant = grant))
    if (!reply.ok) throw HostFailure(reply.error)
    return reply.messages.singleOrNull()?.takeIf { it.id == messageId && !it.translation.isNullOrBlank() }
        ?: throw HostFailure("INVALID")
}
