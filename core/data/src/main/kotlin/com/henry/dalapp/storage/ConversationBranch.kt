package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.CompactionRecord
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
    val boundary = history.asSequence().drop(index + 1).takeWhile { it.role != MessageRole.USER.name }
        .filter { it.role == MessageRole.CHECKPOINT.name }.map { it.toDomain() }.asIterable().rewindMarker()
    return branch to if (boundary == null) copies else copies + boundary.toEntity(branch.id, copies.size)
}

/** Keep only the archive that was folded before the original question and its answer. */
internal fun Iterable<AgentMessage>.rewindMarker(): AgentMessage? {
    val prefix = lastOrNull { it.compaction?.turnStart != null }?.compaction?.turnStart ?: return null
    return AgentMessage(role = MessageRole.CHECKPOINT, content = prefix.content,
        compaction = CompactionRecord(0, 0, prefix.archivedThrough, turnStart = prefix, restored = true))
}
