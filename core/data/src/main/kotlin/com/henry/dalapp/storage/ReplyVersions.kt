package com.henry.dalapp.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.isDelegationEvent
import com.henry.dalapp.agent.validExpression
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** A completed or interrupted answer retained for reading, outside the active transcript. */
@Serializable
data class ReplyVersion(
    val id: String,
    val messages: List<AgentMessage>,
    val interrupted: Boolean,
)

data class RegenerationDraft(val questionId: String, val messages: List<AgentMessage>)

fun latestReplaceableQuestion(messages: List<AgentMessage>): AgentMessage? =
    messages.latestReplaceableQuestionIndex()?.let(messages::get)

internal fun List<AgentMessage>.latestReplaceableQuestionIndex(): Int? {
    val index = indexOfLast { it.role == MessageRole.USER }
    if (index < 0 || this[index].delegationSource != null) return null
    val suffix = subList(index + 1, size)
    return index.takeIf { suffix.none { it.isDelegationEvent } && suffix.any { it.role in replaceableReplyRoles } }
}

private val replaceableReplyRoles = setOf(MessageRole.ASSISTANT, MessageRole.TOOL, MessageRole.NOTICE)

@Entity(
    tableName = "reply_versions",
    foreignKeys = [ForeignKey(entity = MessageEntity::class, parentColumns = ["id"],
        childColumns = ["questionId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["questionId"])],
)
internal data class ReplyVersionRow(
    @PrimaryKey val id: String,
    val questionId: String,
    val state: String,
) {
    companion object {
        const val DRAFT = "DRAFT"
        const val SUPERSEDED = "SUPERSEDED"
        const val INTERRUPTED = "INTERRUPTED"
    }
}

@Entity(
    tableName = "reply_version_messages",
    foreignKeys = [ForeignKey(entity = ReplyVersionRow::class, parentColumns = ["id"],
        childColumns = ["versionId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["versionId", "position"])],
)
internal data class ReplyVersionMessageRow(
    @PrimaryKey val id: String,
    val versionId: String,
    val position: Int,
    val payload: String,
) {
    fun decode(): AgentMessage = decodeVersionMessage(payload)
}

private fun decodeVersionMessage(payload: String): AgentMessage = AgentJson.decodeFromString<AgentMessage>(payload).also {
    check(it.validExpression()) { "Invalid stored reply layout" }
}

internal fun AgentMessage.versionRow(versionId: String, position: Int): ReplyVersionMessageRow {
    require(validExpression()) { "Invalid reply layout" }
    return ReplyVersionMessageRow(id, versionId, position, AgentJson.encodeToString(copy(isStreaming = false)))
}

internal data class ReplyVersionEntry(
    val versionId: String,
    val questionId: String,
    val state: String,
    val payload: String?,
) {
    fun decode(): AgentMessage? = payload?.let(::decodeVersionMessage)
}

private const val VERSION_ENTRIES = """
    SELECT v.id AS versionId, v.questionId, v.state, r.payload
      FROM reply_versions v
      JOIN messages q ON q.id = v.questionId
      LEFT JOIN reply_version_messages r ON r.versionId = v.id
     WHERE q.conversationId = :conversationId
"""
private const val VERSION_ORDER = " ORDER BY v.rowid DESC, r.position ASC"

@Dao
internal interface ReplyVersionDao {
    @Query(VERSION_ENTRIES + " AND (v.state = '${ReplyVersionRow.DRAFT}') = :draft" + VERSION_ORDER)
    fun observe(conversationId: String, draft: Boolean): Flow<List<ReplyVersionEntry>>

    @Query(VERSION_ENTRIES + VERSION_ORDER)
    suspend fun get(conversationId: String): List<ReplyVersionEntry>

    @Query("""SELECT v.* FROM reply_versions v JOIN messages q ON q.id = v.questionId
        WHERE q.conversationId = :owner AND v.state = '${ReplyVersionRow.DRAFT}' LIMIT 1""")
    suspend fun draft(owner: String): ReplyVersionRow?

    @Query("""
        SELECT EXISTS(SELECT 1 FROM reply_versions v JOIN messages q ON q.id = v.questionId
         WHERE v.id IN (:ids) AND q.conversationId != :owner)
    """)
    suspend fun hasForeignVersionIds(owner: String, ids: List<String>): Boolean

    @Insert suspend fun insert(row: ReplyVersionRow)
    @Insert suspend fun insertMessages(rows: List<ReplyVersionMessageRow>)
    @Query("UPDATE reply_version_messages SET payload=:payload WHERE versionId=:version AND id=:id")
    suspend fun updateReceipt(version: String, id: String, payload: String): Int
    @Query("UPDATE reply_versions SET state = :state WHERE id = :id")
    suspend fun updateState(id: String, state: String)
    @Query("DELETE FROM reply_versions WHERE id = :id") suspend fun delete(id: String)
    @Query("SELECT * FROM reply_version_messages WHERE versionId = :id ORDER BY position ASC")
    suspend fun messages(id: String): List<ReplyVersionMessageRow>
    @Query("SELECT COALESCE(MAX(position), -1) FROM reply_version_messages WHERE versionId = :id")
    suspend fun maxPosition(id: String): Int
}

internal fun List<ReplyVersionEntry>.historyByQuestion(): Map<String, List<ReplyVersion>> =
    filter { it.state != ReplyVersionRow.DRAFT }.groupBy { it.questionId }.mapValues { (_, rows) ->
        rows.groupBy { it.versionId }.map { (versionId, entries) ->
            ReplyVersion(versionId, entries.mapNotNull { it.decode() },
                interrupted = entries.first().state == ReplyVersionRow.INTERRUPTED)
        }
    }

internal fun List<ReplyVersionEntry>.asDraft(): RegenerationDraft? {
    val rows = filter { it.state == ReplyVersionRow.DRAFT }
    val first = rows.firstOrNull() ?: return null
    return RegenerationDraft(first.questionId, rows.mapNotNull { it.decode() })
}
