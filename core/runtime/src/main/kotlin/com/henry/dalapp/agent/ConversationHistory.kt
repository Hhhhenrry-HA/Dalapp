package com.henry.dalapp.agent

const val PRIVATE_CONVERSATION = "private"
fun groupConversation(id: String) = "group:$id"

/** All callbacks belong to the executing assistant. On each read, groups are listed from current grants. */
class ConversationHistorySource(
    val memberId: String,
    val privateHistory: suspend () -> List<AgentMessage>,
    val authorizedGroups: suspend () -> List<GroupThread>,
    val lastSyncedAt: suspend (groupId: String) -> Long? = { null },
    val groupWork: suspend (groupId: String) -> List<GroupWork>,
)

/** Select at most one spoken message in another window since this assistant's last turn here. */
fun conversationNotice(
    current: String,
    question: AgentMessage,
    previous: List<AgentMessage>,
    privateHistory: List<AgentMessage>,
    groups: List<GroupThread>,
    memberId: String,
): ConversationNotice? {
    val lastHere = previous.asSequence().filter {
        it.id != question.id && it.createdAt <= question.createdAt && (it.role == MessageRole.USER || it.isSpokenReply())
    }.maxOfOrNull { it.createdAt } ?: Long.MIN_VALUE
    fun eligible(at: Long) = at > lastHere && at <= question.createdAt
    return sequence {
        if (current != PRIVATE_CONVERSATION) {
            privateHistory.lastOrNull { it.isSpokenReply() && eligible(it.createdAt) }?.let {
                yield(ConversationNotice(PRIVATE_CONVERSATION, "私聊", it.createdAt))
            }
        }
        for (group in groups) {
            val route = groupConversation(group.id)
            if (route == current) continue
            group.events.lastOrNull { it.sender?.id == memberId && eligible(it.createdAt) }?.let {
                yield(ConversationNotice(route, group.profile.title.take(128), it.createdAt))
            }
        }
    }.maxByOrNull { it.spokenAt }
}

private fun AgentMessage.isSpokenReply() = role == MessageRole.ASSISTANT && toolCalls.isEmpty() &&
    compaction == null && !isError && !isStreaming && !isDelegationEvent && (content.isNotBlank() || attachments.isNotEmpty())
