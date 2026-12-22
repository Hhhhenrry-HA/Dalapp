package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ConversationHistorySource
import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupWork
import com.henry.dalapp.agent.PRIVATE_CONVERSATION
import com.henry.dalapp.agent.conversationNotice
import com.henry.dalapp.agent.groupConversation
import com.henry.dalapp.storage.DalappRepository

internal fun DalappRepository.conversationHistory(owner: String) = ConversationHistorySource(
    memberId = owner,
    privateHistory = { getMessages(owner) },
    authorizedGroups = { groups.authorizedGroups(owner) },
    groupWork = { groups.work(it, owner) },
)

internal suspend fun ConversationHistorySource.privateQuestion(question: AgentMessage, history: List<AgentMessage>): AgentMessage =
    question.copy(conversationNotice = conversationNotice(PRIVATE_CONVERSATION, question, history, history, authorizedGroups(), memberId))

internal suspend fun ConversationHistorySource.groupQuestion(question: AgentMessage, input: GroupInput, work: List<GroupWork>): AgentMessage {
    if (input.thread.events.single { it.id == input.triggerId }.sender != null) return question
    return question.copy(conversationNotice = conversationNotice(groupConversation(input.thread.id), question,
        work.flatMap { it.records }, privateHistory(), authorizedGroups(), memberId))
}
