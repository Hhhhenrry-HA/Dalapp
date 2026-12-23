package com.henry.dalapp.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.MessageAttachment
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString

/** Local editor state is excluded from backup and model history. */
@Entity(tableName = "chat_drafts")
internal data class DraftRow(@PrimaryKey val owner: String, val body: String, val files: String) {
    fun decode() = LocalDraft(owner, body, AgentJson.decodeFromString<List<MessageAttachment>>(files))
}

data class LocalDraft(val owner: String?, val text: String, val attachments: List<MessageAttachment>) {
    internal fun row() = DraftRow(checkNotNull(owner), text, AgentJson.encodeToString(attachments))
}

@Entity(tableName = "chat_positions")
data class ReadingMark(
    @PrimaryKey val owner: String,
    val messageId: String,
    val itemIndex: Int,
    val offset: Int,
    val atEnd: Boolean,
    val seenId: String?,
    val seenLength: Int,
)

/** Only a receipt and partial text survive process death. Never persist runnable tools or approvals. */
@Entity(tableName = "chat_inflight")
internal data class InflightRow(@PrimaryKey val owner: String, val replyId: String? = null, val body: String = "")

internal data class LocalInboxDraftRow(val owner: String, val body: String, val hasAttachments: Boolean)
internal data class GroupInboxDraftRow(val chatId: String, val content: String, val hasAttachments: Boolean)

/** Committed with imported history; acknowledged only after the separate phone UI store rebases. */
@Entity(tableName = "pending_chat_resets")
internal data class PendingChatReset(@PrimaryKey val owner: String)

/** A saved Activity can predate a completed copy. Keep only recent request IDs, never URI grants or content. */
@Entity(
    tableName = "draft_receipts",
    foreignKeys = [ForeignKey(
        entity = ConversationEntity::class, parentColumns = ["id"], childColumns = ["owner"],
        onDelete = ForeignKey.CASCADE,
    )],
)
internal data class DraftReceipts(@PrimaryKey val owner: String, val tokens: String)

internal suspend fun LocalChatDao.receipts(owner: String): List<String> =
    receipt(owner)?.let { AgentJson.decodeFromString<List<String>>(it.tokens) }.orEmpty()

/** Called inside the same transaction as the draft write. A stale snapshot may contain a whole FIFO. */
internal suspend fun LocalChatDao.recordReceipt(owner: String, token: String) {
    val prior = receipts(owner)
    check(token.isNotBlank() && token !in prior)
    save(DraftReceipts(owner, AgentJson.encodeToString((prior + token).takeLast(MAX_SHARE_RECEIPTS))))
}

@Dao
internal interface LocalChatDao {
    @Query("SELECT * FROM draft_receipts WHERE owner=:owner") suspend fun receipt(owner: String): DraftReceipts?
    @Upsert suspend fun save(row: DraftReceipts)
    @Upsert suspend fun queueResets(rows: List<PendingChatReset>)
    @Query("SELECT owner FROM pending_chat_resets") suspend fun pendingResets(): List<String>
    @Query("DELETE FROM pending_chat_resets") suspend fun acknowledgeResets()
    @Query("""SELECT d.owner, d.body, d.files != '[]' AS hasAttachments
        FROM chat_drafts d JOIN local_assistants a ON a.conversationId = d.owner""")
    fun observeInboxDrafts(): Flow<List<LocalInboxDraftRow>>

    @Query("""SELECT g.id AS chatId, m.content, m.attachmentsJson != '[]' AS hasAttachments
        FROM conversations g JOIN conversations d ON d.id = :draftPrefix || substr(g.id, length(:groupPrefix) + 1)
        JOIN messages m ON m.id = d.id AND m.conversationId = d.id
        WHERE instr(g.id, :groupPrefix) = 1 AND g.journalHomeKey IS NULL AND d.journalHomeKey IS NULL
          AND NOT EXISTS (SELECT 1 FROM local_assistants a WHERE a.conversationId IN (g.id, d.id))""")
    fun observeGroupInboxDrafts(groupPrefix: String, draftPrefix: String): Flow<List<GroupInboxDraftRow>>

    @Query("SELECT * FROM chat_drafts") suspend fun drafts(): List<DraftRow>
    @Query("SELECT * FROM chat_drafts WHERE owner=:id") suspend fun draft(id: String): DraftRow?
    @Upsert suspend fun save(row: DraftRow)
    @Query("DELETE FROM chat_drafts WHERE owner=:id") suspend fun clearDraft(id: String)

    @Query("SELECT * FROM chat_positions") suspend fun positions(): List<ReadingMark>
    @Upsert suspend fun save(row: ReadingMark)
    @Query("DELETE FROM chat_positions WHERE owner=:id") suspend fun clearPosition(id: String)

    @Upsert suspend fun start(row: InflightRow)
    // A delayed stream update must never revive an answer already committed with tool calls.
    @Query("""UPDATE chat_inflight SET replyId=:replyId, body=:text WHERE owner=:id
        AND NOT EXISTS(SELECT 1 FROM messages WHERE id=:replyId)
        AND NOT EXISTS(SELECT 1 FROM reply_version_messages WHERE id=:replyId)""")
    suspend fun checkpoint(id: String, replyId: String?, text: String)
    @Query("SELECT EXISTS(SELECT 1 FROM chat_inflight WHERE owner=:id)") suspend fun isRunning(id: String): Boolean
    @Query("SELECT * FROM chat_inflight") suspend fun unfinished(): List<InflightRow>
    @Query("DELETE FROM chat_inflight WHERE owner=:id") suspend fun finish(id: String): Int
}
