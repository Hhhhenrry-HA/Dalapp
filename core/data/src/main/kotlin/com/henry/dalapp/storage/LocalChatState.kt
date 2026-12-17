package com.henry.dalapp.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.MessageAttachment
import kotlinx.serialization.encodeToString

/** Local editor state is excluded from backup and model history. The empty key is the new chat. */
@Entity(tableName = "chat_drafts")
internal data class DraftRow(@PrimaryKey val owner: String, val body: String, val files: String) {
    fun decode() = LocalDraft(owner.ifEmpty { null }, body, AgentJson.decodeFromString<List<MessageAttachment>>(files))
}

data class LocalDraft(val owner: String?, val text: String, val attachments: List<MessageAttachment>) {
    internal fun row() = DraftRow(owner.orEmpty(), text, AgentJson.encodeToString(attachments))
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

@Dao
internal interface LocalChatDao {
    @Query("SELECT * FROM chat_drafts") suspend fun drafts(): List<DraftRow>
    @Query("SELECT * FROM chat_drafts WHERE owner=:id") suspend fun draft(id: String): DraftRow?
    @Upsert suspend fun save(row: DraftRow)
    @Query("DELETE FROM chat_drafts WHERE owner=:id") suspend fun clearDraft(id: String)
    @Query("SELECT COUNT(*) FROM chat_drafts WHERE instr(files, :fileName) > 0")
    suspend fun countFileReferences(fileName: String): Int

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

internal val localChatMigration = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE chat_drafts (owner TEXT NOT NULL PRIMARY KEY, body TEXT NOT NULL, files TEXT NOT NULL)")
        db.execSQL("CREATE TABLE chat_positions (owner TEXT NOT NULL PRIMARY KEY, messageId TEXT NOT NULL, itemIndex INTEGER NOT NULL, offset INTEGER NOT NULL, atEnd INTEGER NOT NULL, seenId TEXT, seenLength INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE chat_inflight (owner TEXT NOT NULL PRIMARY KEY, replyId TEXT, body TEXT NOT NULL)")
    }
}
