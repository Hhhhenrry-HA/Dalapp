package com.henry.dalapp.storage

import com.henry.dalapp.agent.MessageRole
import java.util.UUID

/** Copy through the selected question, never reuse a message primary key across conversations. */
internal fun ConversationEntity.branchThrough(
    history: List<MessageEntity>,
    questionId: String,
    editedText: String?,
    newTitle: String,
): Pair<ConversationEntity, List<MessageEntity>> {
    val index = history.indexOfFirst { it.id == questionId && it.role == MessageRole.USER.name }
    require(index >= 0)
    val now = System.currentTimeMillis()
    val branch = copy(id = UUID.randomUUID().toString(), title = newTitle,
        pinned = false, createdAt = now, updatedAt = now)
    val copies = history.take(index + 1).mapIndexed { position, row ->
        require(row.conversationId == id)
        val copy = row.copy(id = UUID.randomUUID().toString(), conversationId = branch.id, position = position)
        if (position == index && editedText != null) {
            copy.copy(content = editedText, translation = null, providerPayloadJson = null, createdAt = now)
        } else copy
    }
    return branch to copies
}
