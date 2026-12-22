package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ConversationHistorySource
import com.henry.dalapp.agent.GroupTurn
import com.henry.dalapp.agent.PRIVATE_CONVERSATION
import com.henry.dalapp.agent.conversationNotice
import com.henry.dalapp.agent.groupConversation
import com.henry.dalapp.host.HostedId

internal fun ServerStore.conversationHistory(owner: String, serverId: String) = ConversationHistorySource(
    memberId = HostedId(serverId, owner).key,
    privateHistory = { history(owner) },
    authorizedGroups = { authorizedGroups(owner) },
    lastSyncedAt = { groupReplicaConfirmedAt(owner, it) },
    groupWork = { groupWork(owner, it, excluding = "") },
)

/** Admission runs on the assistant lane. The result is embedded in the transaction's original question. */
internal fun ServerStore.withConversationNotice(owner: String, serverId: String, question: AgentMessage, group: GroupTurn?): AgentMessage {
    val input = group?.input
    if (input != null && input.thread.events.single { it.id == input.triggerId }.sender != null) return question
    val privateHistory = history(owner)
    val window = input?.thread?.id?.let(::groupConversation) ?: PRIVATE_CONVERSATION
    val previous = if (input == null) privateHistory else groupWork(owner, input.thread.id, excluding = "").flatMap { it.records }
    return question.copy(conversationNotice = conversationNotice(window, question, previous, privateHistory,
        authorizedGroups(owner), HostedId(serverId, owner).key))
}
