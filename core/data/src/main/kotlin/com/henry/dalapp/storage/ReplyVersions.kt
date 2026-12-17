package com.henry.dalapp.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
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
    messages.latestReplaceableQuestionIndex(AgentMessage::role)?.let(messages::get)

internal fun <T> List<T>.latestReplaceableQuestionIndex(role: (T) -> MessageRole?): Int? {
    val index = indexOfLast { role(it) == MessageRole.USER }
    if (index < 0) return null
    return index.takeIf {
        subList(index + 1, size).any { row -> role(row) in replaceableReplyRoles }
    }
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
    fun decode(): AgentMessage = AgentJson.decodeFromString(payload)
}

internal fun AgentMessage.versionRow(versionId: String, position: Int) =
    ReplyVersionMessageRow(id, versionId, position, AgentJson.encodeToString(copy(isStreaming = false)))

internal data class ReplyVersionEntry(
    val versionId: String,
    val questionId: String,
    val state: String,
    val payload: String?,
) {
    fun decode(): AgentMessage? = payload?.let { AgentJson.decodeFromString<AgentMessage>(it) }
}

private const val VERSION_ENTRIES = """
    SELECT v.id AS versionId, v.questionId, v.state, r.payload
      FROM reply_versions v
      JOIN messages q ON q.id = v.questionId
      LEFT JOIN reply_version_messages r ON r.versionId = v.id
     WHERE q.conversationId = :conversationId
     ORDER BY v.rowid DESC, r.position ASC
"""

@Dao
internal interface ReplyVersionDao {
    @Query(VERSION_ENTRIES)
    fun observe(conversationId: String): Flow<List<ReplyVersionEntry>>

    @Query(VERSION_ENTRIES)
    suspend fun get(conversationId: String): List<ReplyVersionEntry>

    @Query("""SELECT v.* FROM reply_versions v JOIN messages q ON q.id = v.questionId
        WHERE q.conversationId = :owner AND v.state = 'DRAFT' LIMIT 1""")
    suspend fun draft(owner: String): ReplyVersionRow?

    @Insert suspend fun insert(row: ReplyVersionRow)
    @Insert suspend fun insertMessages(rows: List<ReplyVersionMessageRow>)
    @Query("UPDATE reply_versions SET state = :state WHERE id = :id")
    suspend fun updateState(id: String, state: String)
    @Query("DELETE FROM reply_versions WHERE id = :id") suspend fun delete(id: String)
    @Query("SELECT * FROM reply_version_messages WHERE versionId = :id ORDER BY position ASC")
    suspend fun messages(id: String): List<ReplyVersionMessageRow>
    @Query("SELECT COALESCE(MAX(position), -1) FROM reply_version_messages WHERE versionId = :id")
    suspend fun maxPosition(id: String): Int
    @Query("SELECT COUNT(*) FROM reply_version_messages WHERE instr(payload, :filename) > 0")
    suspend fun countAttachmentReferences(filename: String): Int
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
    return RegenerationDraft(first.questionId, rows.mapNotNull { row -> row.payload?.let { AgentJson.decodeFromString<AgentMessage>(it) } })
}

internal val replyVersionMigration = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE `reply_versions` (`id` TEXT NOT NULL, `questionId` TEXT NOT NULL,
            `state` TEXT NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`questionId`) REFERENCES `messages`(`id`)
            ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX `index_reply_versions_questionId` ON `reply_versions` (`questionId`)")
        db.execSQL("""CREATE TABLE `reply_version_messages` (`id` TEXT NOT NULL, `versionId` TEXT NOT NULL,
            `position` INTEGER NOT NULL, `payload` TEXT NOT NULL, PRIMARY KEY(`id`),
            FOREIGN KEY(`versionId`) REFERENCES `reply_versions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX `index_reply_version_messages_versionId_position` ON `reply_version_messages` (`versionId`, `position`)")
    }
}
