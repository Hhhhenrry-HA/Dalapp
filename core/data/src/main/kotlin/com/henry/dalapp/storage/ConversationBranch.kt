package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyContinuation
import com.henry.dalapp.agent.isDelegationEvent
import com.henry.dalapp.agent.replyContinuation

class RegenerationContinuation internal constructor(
    val versionId: String,
    val notice: AgentMessage,
    val continuation: ReplyContinuation,
)

/** A failed replacement owns feedback even if its last operation cannot be resumed. */
fun latestRegenerationAttempt(history: List<AgentMessage>, versions: Map<String, List<ReplyVersion>>): ReplyVersion? {
    val question = latestReplaceableQuestion(history) ?: return null
    return versions[question.id]?.firstOrNull()?.takeIf { it.interrupted && it.baseTailId == history.last().id }
}

/** A replacement can resume only while it is the newest version against its exact main tail. */
fun latestRegenerationContinuation(
    history: List<AgentMessage>,
    versions: Map<String, List<ReplyVersion>>,
): RegenerationContinuation? {
    val index = history.latestReplaceableQuestionIndex() ?: return null
    val newest = versions[history[index].id]?.firstOrNull() ?: return null
    return history.regenerationContinuation(index, newest)
}

internal fun List<AgentMessage>.regenerationContinuation(index: Int, version: ReplyVersion): RegenerationContinuation? {
    if (!version.interrupted || version.baseTailId != last().id) return null
    val rows = version.messages
    if (!rows.validVersionQuestion()) return null
    val notice = rows.lastOrNull()?.takeIf { it.recovery != null } ?: return null
    val original = this[index]
    val edit = rows.versionQuestion()
    val question = if (edit == null) original else original.copy(content = edit.content, translation = null)
    val suffix = if (edit == null) rows else rows.drop(1)
    val continuation = (take(index) + question + suffix).replyContinuation() ?: return null
    return RegenerationContinuation(version.id, notice, continuation)
}

/** A version records the question text but never duplicates the live question's attachments or metadata. */
internal fun questionSnapshot(text: String): AgentMessage = AgentMessage(role = MessageRole.USER, content = text)

internal fun List<AgentMessage>.versionQuestion(): AgentMessage? = firstOrNull()?.takeIf { it.role == MessageRole.USER }

internal fun List<AgentMessage>.validVersionQuestion(): Boolean = withIndex().all { (position, row) ->
    row.role != MessageRole.USER || position == 0 && !row.isDelegationEvent && row == AgentMessage(
        id = row.id, role = MessageRole.USER, content = row.content, createdAt = row.createdAt,
    )
}
