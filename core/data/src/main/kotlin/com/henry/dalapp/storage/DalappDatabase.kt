package com.henry.dalapp.storage

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.henry.dalapp.tasks.TaskDao
import com.henry.dalapp.tasks.TaskRow
import com.henry.dalapp.tasks.TaskRunRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private const val ATTACHMENT_CLEANUP_VERSION = 13
private const val CONVERSATION_NOTICE_VERSION = 14
private const val INBOX_STORAGE_VERSION = 15
private const val FRIEND_EXPRESSION_VERSION = 16
internal const val DATABASE_VERSION = 17

internal val ADD_REPLY_RECOVERY: Migration = object : Migration(FRIEND_EXPRESSION_VERSION, DATABASE_VERSION) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN recoveryJson TEXT DEFAULT NULL")
        db.execSQL("ALTER TABLE messages ADD COLUMN requiresReview INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE reply_versions ADD COLUMN baseTailId TEXT DEFAULT NULL")
    }
}

internal val ADD_FRIEND_EXPRESSION: Migration = object : Migration(INBOX_STORAGE_VERSION, FRIEND_EXPRESSION_VERSION) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE local_assistants ADD COLUMN expressionJson TEXT DEFAULT NULL")
        db.execSQL("ALTER TABLE messages ADD COLUMN expressionJson TEXT DEFAULT NULL")
        db.execSQL("""CREATE TABLE `assistant_portraits` (`owner` TEXT NOT NULL, `id` TEXT NOT NULL,
            `bytes` BLOB NOT NULL, PRIMARY KEY(`owner`, `id`),
            FOREIGN KEY(`owner`) REFERENCES `local_assistants`(`conversationId`) ON UPDATE NO ACTION ON DELETE CASCADE)""")
    }
}

internal val ADD_INBOX_STORAGE: Migration = object : Migration(CONVERSATION_NOTICE_VERSION, INBOX_STORAGE_VERSION) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE task_runs ADD COLUMN kind TEXT")
        db.execSQL("ALTER TABLE task_runs ADD COLUMN claimedAssistantId TEXT")
        db.execSQL("UPDATE task_runs SET kind = pendingNotice WHERE pendingNotice IS NOT NULL")
        db.execSQL("CREATE TABLE `pending_chat_resets` (`owner` TEXT NOT NULL PRIMARY KEY)")
        db.execSQL("CREATE TABLE `draft_receipts` (`owner` TEXT NOT NULL PRIMARY KEY, `tokens` TEXT NOT NULL, " +
            "FOREIGN KEY(`owner`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
    }
}

private val ADD_CONVERSATION_NOTICE = object : Migration(ATTACHMENT_CLEANUP_VERSION, CONVERSATION_NOTICE_VERSION) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE messages ADD COLUMN conversationNoticeJson TEXT")
    }
}

private val ADD_ATTACHMENT_CLEANUP = object : Migration(SERVICE_SPLIT_VERSION, ATTACHMENT_CLEANUP_VERSION) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE `pending_attachment_deletes` (`fileName` TEXT NOT NULL PRIMARY KEY)")
    }
}

data class GroupJournalHead(val id: String, val lastMessageId: String?)

private const val HIDDEN_JOURNALS = " FROM conversations c WHERE instr(c.id, :prefix) = 1 AND c.journalHomeKey IS NULL" +
    " AND NOT EXISTS (SELECT 1 FROM local_assistants a WHERE a.conversationId = c.id) ORDER BY c.updatedAt DESC, c.id"

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC")
    suspend fun getAll(): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE journalHomeKey=:home AND instr(id, 'handoff:')=1 ORDER BY createdAt DESC")
    suspend fun received(home: String): List<ConversationEntity>

    @Query("SELECT c.id, (SELECT m.id FROM messages m WHERE m.conversationId = c.id ORDER BY m.position DESC LIMIT 1) " +
        "AS lastMessageId" + HIDDEN_JOURNALS)
    fun observeJournalHeads(prefix: String): Flow<List<GroupJournalHead>>

    @Query("SELECT c.id" + HIDDEN_JOURNALS)
    suspend fun journalIds(prefix: String): List<String>

    // Serialized metadata only widens the candidate set; search text is never matched against JSON.
    @Query(
        """
        SELECT m.id AS messageId, m.conversationId, c.title AS conversationTitle,
               m.position, m.role, CASE WHEN m.role='ASSISTANT' AND m.toolCallsJson<>'[]' THEN '' ELSE m.content END AS content,
               m.createdAt, CASE WHEN m.role='ASSISTANT' AND m.toolCallsJson<>'[]'
                   THEN length(CAST(m.toolCallsJson AS BLOB)) ELSE 0 END AS callsBytes,
               m.delegationSourceJson IS NOT NULL AS delegated, m.expressionJson,
               CASE WHEN m.role='ASSISTANT' AND m.toolCallsJson='[]' AND m.attachmentsJson<>'[]'
                   THEN length(CAST(m.attachmentsJson AS BLOB)) ELSE 0 END AS attachmentsBytes
        FROM messages m
        JOIN conversations c ON c.id = m.conversationId
        JOIN local_assistants owner ON owner.conversationId = c.id
        WHERE m.role IN ('USER', 'ASSISTANT') AND m.isError=0 AND m.delegationSourceJson IS NULL
          AND (:ownerId IS NULL OR m.conversationId = :ownerId)
          AND (:beforeTime IS NULL OR m.createdAt < :beforeTime OR
               (m.createdAt = :beforeTime AND m.id < :beforeId))
          AND (
              ((m.role='USER' OR m.toolCallsJson='[]') AND m.content LIKE '%' || :query || '%' ESCAPE '\')
              OR (m.role='ASSISTANT' AND m.toolCallsJson='[]' AND (m.expressionJson IS NOT NULL OR m.attachmentsJson<>'[]'))
               OR (m.role = 'ASSISTANT' AND instr(m.toolCallsJson, :deliveryTool) > 0)
          )
        ORDER BY m.createdAt DESC, m.id DESC
        LIMIT :pageSize
        """,
    )
    suspend fun searchMessagePage(
        query: String, deliveryTool: String, beforeTime: Long?, beforeId: String?, pageSize: Int, ownerId: String?,
    ): List<MessageSearchCandidate>

    @Upsert
    suspend fun upsert(entity: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT EXISTS(SELECT 1 FROM local_assistants a JOIN messages m ON m.conversationId=a.conversationId)")
    fun observePrivatePreviewInvalidation(): Flow<Boolean>

    @Query(LOCAL_PLAIN_HEADS)
    suspend fun plainPreviewHeads(): List<LocalPlainPreview>

    @Query(LOCAL_DELIVERY_PAGE)
    suspend fun previewDeliveryPage(owner: String, position: Long): List<LocalDeliveryPreview>

    @Query(LOCAL_DELIVERY_RECEIPTS)
    suspend fun previewDeliveryReceipts(ids: List<String>): List<LocalDeliveryReceipt>

    @Query("SELECT substr(CAST(toolCallsJson AS BLOB),:start,:len) FROM messages WHERE id=:id")
    suspend fun previewCallsChunk(id: String, start: Int, len: Int): ByteArray

    @Query("SELECT substr(CAST(attachmentsJson AS BLOB),:start,:len) FROM messages WHERE id=:id")
    suspend fun previewAttachmentChunk(id: String, start: Int, len: Int): ByteArray

    @Query("SELECT substr(CAST(content AS BLOB),:start,:len) FROM messages WHERE id=:id")
    suspend fun previewContentChunk(id: String, start: Int, len: Int): ByteArray

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY position ASC")
    fun observeMessages(conversationId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY position ASC")
    suspend fun getMessages(conversationId: String): List<MessageEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE conversationId = :owner AND id = :messageId)")
    suspend fun ownsMessage(owner: String, messageId: String): Boolean

    @Query("SELECT id FROM messages WHERE conversationId = :conversationId ORDER BY position DESC LIMIT 1")
    suspend fun historyTailId(conversationId: String): String?

    @Query("SELECT attachmentsJson FROM messages WHERE conversationId = :conversationId AND attachmentsJson <> '[]'")
    suspend fun historyAttachmentLists(conversationId: String): List<String>

    @Query("""
        SELECT * FROM messages WHERE conversationId = :id AND position >= (
            SELECT MAX(position) FROM messages WHERE conversationId = :id AND role = 'USER'
        ) ORDER BY position
    """)
    suspend fun latestTurn(id: String): List<MessageEntity>

    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM messages WHERE id IN (:ids) AND conversationId != :owner
            UNION ALL
            SELECT 1 FROM reply_version_messages r
            JOIN reply_versions v ON v.id = r.versionId JOIN messages q ON q.id = v.questionId
            WHERE r.id IN (:ids) AND q.conversationId != :owner
        )
    """)
    suspend fun hasForeignMessageIds(owner: String, ids: List<String>): Boolean

    @Query("SELECT * FROM messages WHERE conversationId=:owner AND role='USER' AND id=:id")
    suspend fun liveUserMessage(owner: String, id: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE conversationId=:owner AND role='TOOL' AND id IN (:ids)")
    suspend fun liveToolMessages(owner: String, ids: List<String>): List<MessageEntity>

    @Query("SELECT COALESCE(MAX(position), -1) FROM messages WHERE conversationId = :conversationId")
    suspend fun maxPosition(conversationId: String): Int

    @Upsert
    suspend fun upsertMessage(entity: MessageEntity)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND id IN (:ids)")
    suspend fun deleteMessages(conversationId: String, ids: List<String>)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND position >= :fromPosition")
    suspend fun deleteFromPosition(conversationId: String, fromPosition: Int)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun clearMessages(conversationId: String)

    @Query("UPDATE messages SET content=:body WHERE conversationId=:owner AND id=:id AND role='NOTICE'")
    suspend fun redactContinuation(owner: String, id: String, body: String)

    @Query("UPDATE messages SET recoveryJson=NULL WHERE conversationId=:owner AND id IN (:ids)")
    suspend fun clearReplyRecovery(owner: String, ids: List<String>)

    @Query("UPDATE messages SET content=:text, translation=NULL WHERE conversationId=:owner AND id=:question AND role='USER'")
    suspend fun updateQuestionText(owner: String, question: String, text: String): Int

    @Query("UPDATE messages SET translation = :translation WHERE id = :messageId")
    suspend fun updateTranslation(messageId: String, translation: String?)

    @Insert
    suspend fun insertMessages(messages: List<MessageEntity>)

    @Transaction
    suspend fun startConversation(conversation: ConversationEntity, history: List<MessageEntity>) {
        require(history.all { it.conversationId == conversation.id })
        upsert(conversation)
        insertMessages(history)
    }

    @Transaction
    suspend fun appendToHistory(id: String, message: MessageEntity) {
        require(message.conversationId == id)
        insertMessages(listOf(message.copy(position = maxPosition(id) + 1)))
        touchConversation(id, System.currentTimeMillis())
    }

    @Transaction
    suspend fun replaceMessages(conversationId: String, messages: List<MessageEntity>, updatedAt: Long) {
        clearMessages(conversationId)
        if (messages.isNotEmpty()) insertMessages(messages)
        touchConversation(conversationId, updatedAt)
    }

    @Query("UPDATE conversations SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touchConversation(id: String, updatedAt: Long)
}

@Dao
interface RequestLogDao {
    @Query("SELECT * FROM request_logs ORDER BY createdAt DESC LIMIT 200")
    fun observeRecent(): Flow<List<RequestLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: RequestLogEntity)

    @Query("DELETE FROM request_logs WHERE id NOT IN (SELECT id FROM request_logs ORDER BY createdAt DESC LIMIT 200)")
    suspend fun trimToLatest200()

    @Query("DELETE FROM request_logs WHERE instr(conversationId, :prefix) = 1")
    suspend fun deleteGroupRequests(prefix: String)

    // Older builds kept body previews and upstream text. Retain counters and success/failure only.
    @Query("""UPDATE request_logs SET url='', requestBodyPreview='', responsePreview='',
        errorMessage=CASE WHEN errorMessage IS NULL THEN NULL ELSE '' END
        WHERE url!='' OR requestBodyPreview!='' OR responsePreview!='' OR errorMessage!=''""")
    suspend fun removeDiagnosticContent()

    @Query("DELETE FROM request_logs")
    suspend fun clearAll()
}

// Bound each result row by bytes, not characters: body and title can both be larger than CursorWindow.
private const val MEMORY_CHUNK_BYTES = 256 * 1024
private const val MEMORY_TITLE_BYTES = "CAST(d.title AS BLOB)"
private const val MEMORY_BODY_BYTES = "CAST(d.body AS BLOB)"
private const val MEMORY_READ_COLUMNS = "d.rowid, d.path, d.updatedAt, d.scope, " +
    "length($MEMORY_TITLE_BYTES) AS titleSize, length($MEMORY_BODY_BYTES) AS bodySize, " +
    "ifnull(substr($MEMORY_TITLE_BYTES, 1, $MEMORY_CHUNK_BYTES), x'') AS title, " +
    "ifnull(substr($MEMORY_BODY_BYTES, 1, $MEMORY_CHUNK_BYTES), x'') AS body"

// Room projections only; these are not entities and do not change either memory table.
data class MemoryReadRow(
    val rowid: Long,
    val scope: String,
    val path: String,
    val updatedAt: Long,
    val titleSize: Int,
    val bodySize: Int,
    val title: ByteArray,
    val body: ByteArray,
)

data class MemoryReadChunks(val title: ByteArray, val body: ByteArray)

@Dao
interface MemoryDao {
    @Query("SELECT EXISTS(SELECT 1 FROM memory_docs WHERE scope = :scope)")
    fun observeInvalidations(scope: String): Flow<Boolean>

    // Room's query Flow emits on table invalidation even when the flag's value is unchanged.
    fun observeAll(scope: String): Flow<List<MemoryDocEntity>> = observeInvalidations(scope).map { getAll(scope) }

    @Query("SELECT $MEMORY_READ_COLUMNS FROM memory_docs d WHERE d.scope = :scope ORDER BY d.updatedAt DESC")
    suspend fun getReadRows(scope: String): List<MemoryReadRow>

    @Transaction
    suspend fun getAll(scope: String): List<MemoryDocEntity> = getReadRows(scope).map { readDocument(it) }

    @Query("SELECT $MEMORY_READ_COLUMNS FROM memory_docs d WHERE d.scope = :scope AND d.path = :path LIMIT 1")
    suspend fun findReadRow(path: String, scope: String): MemoryReadRow?

    @Transaction
    suspend fun findByPath(path: String, scope: String): MemoryDocEntity? = findReadRow(path, scope)?.let { readDocument(it) }

    @Query("SELECT rowid FROM memory_docs WHERE scope = :scope AND path = :path LIMIT 1")
    suspend fun findRowIdByPath(path: String, scope: String): Long?

    @Query(
        """
        SELECT ifnull(substr($MEMORY_TITLE_BYTES, :start, $MEMORY_CHUNK_BYTES), x'') AS title,
               ifnull(substr($MEMORY_BODY_BYTES, :start, $MEMORY_CHUNK_BYTES), x'') AS body
        FROM memory_docs d WHERE d.rowid = :rowid AND d.scope = :scope
        """,
    )
    suspend fun readChunks(rowid: Long, start: Int, scope: String): MemoryReadChunks

    // Called inside the read transaction so all chunks describe the same row version.
    private suspend fun readDocument(row: MemoryReadRow): MemoryDocEntity {
        val title = if (row.title.size == row.titleSize) row.title else row.title.copyOf(row.titleSize)
        val body = if (row.body.size == row.bodySize) row.body else row.body.copyOf(row.bodySize)
        for (offset in MEMORY_CHUNK_BYTES until maxOf(title.size, body.size) step MEMORY_CHUNK_BYTES) {
            val chunks = readChunks(row.rowid, offset + 1, row.scope) // SQLite substr uses a one-based byte offset for blobs.
            if (offset < title.size) chunks.title.copyInto(title, offset)
            if (offset < body.size) chunks.body.copyInto(body, offset)
        }
        return MemoryDocEntity(row.rowid, row.path, title.decodeToString(), body.decodeToString(), row.updatedAt, row.scope)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(doc: MemoryDocEntity)

    @Query("DELETE FROM memory_docs WHERE scope = :scope AND path = :path")
    suspend fun deleteByPath(path: String, scope: String)

    @Query("DELETE FROM memory_docs WHERE scope = :scope")
    suspend fun deleteScope(scope: String)

    @Transaction
    suspend fun applyDocumentChanges(removed: List<String>, documents: List<MemoryDocEntity>, scope: String) {
        require(scope.isNotBlank() && documents.all { it.scope == scope })
        for (path in removed) deleteByPath(path, scope)
        for (document in documents) upsert(document)
    }

    @Query(
        """
        SELECT $MEMORY_READ_COLUMNS FROM memory_docs d
        JOIN memory_docs_fts f ON d.rowid = f.docid
        WHERE d.scope = :scope AND memory_docs_fts MATCH :ftsQuery
        ORDER BY d.updatedAt DESC
        LIMIT 20
        """,
    )
    suspend fun searchFtsRows(ftsQuery: String, scope: String): List<MemoryReadRow>

    @Transaction
    suspend fun searchFts(ftsQuery: String, scope: String): List<MemoryDocEntity> = searchFtsRows(ftsQuery, scope).map { readDocument(it) }

    @Query(
        """
        SELECT $MEMORY_READ_COLUMNS FROM memory_docs d
        WHERE d.scope = :scope AND (d.title LIKE '%' || :query || '%' OR d.body LIKE '%' || :query || '%' OR d.path LIKE '%' || :query || '%')
        ORDER BY d.updatedAt DESC
        LIMIT 20
        """,
    )
    suspend fun searchLikeRows(query: String, scope: String): List<MemoryReadRow>

    @Transaction
    suspend fun searchLike(query: String, scope: String): List<MemoryDocEntity> = searchLikeRows(query, scope).map { readDocument(it) }

    @Transaction
    suspend fun search(ftsQuery: String?, query: String, scope: String): List<MemoryDocEntity> {
        val ftsHits = try {
            if (ftsQuery == null) emptyList() else searchFtsRows(ftsQuery, scope)
        } catch (_: SQLiteException) {
            emptyList() // LIKE still supports punctuation and fragments outside the FTS tokenizer.
        }
        return (ftsHits + searchLikeRows(query, scope)).distinctBy { it.path }.map { readDocument(it) }
    }
}

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        RequestLogEntity::class,
        MemoryDocEntity::class,
        MemoryDocFtsEntity::class,
        DraftRow::class, DraftReceipts::class, ReadingMark::class, InflightRow::class, PendingAttachmentDelete::class, PendingChatReset::class,
        ReplyVersionRow::class, ReplyVersionMessageRow::class,
        TaskRow::class, TaskRunRow::class,
        AssistantRow::class, AssistantPortraitRow::class, AssistantHomeRow::class, DelegationRow::class,
    ],
    version = DATABASE_VERSION,
    exportSchema = false,
)
abstract class DalappDatabase : RoomDatabase() {
    internal abstract fun localChatDao(): LocalChatDao
    internal abstract fun attachmentCleanupDao(): AttachmentCleanupDao
    internal abstract fun replyVersionDao(): ReplyVersionDao
    internal abstract fun taskDao(): TaskDao
    internal abstract fun assistantDao(): AssistantDao
    internal abstract fun delegationDao(): DelegationDao
    abstract fun conversationDao(): ConversationDao
    abstract fun requestLogDao(): RequestLogDao
    abstract fun memoryDao(): MemoryDao

    companion object {
        internal fun build(context: Context, services: ServiceDatabase): DalappDatabase = Room.databaseBuilder(
            context.applicationContext, DalappDatabase::class.java, "dalapp.db",
        ).addMigrations(SplitServices(services), ADD_ATTACHMENT_CLEANUP, ADD_CONVERSATION_NOTICE, ADD_INBOX_STORAGE,
            ADD_FRIEND_EXPRESSION, ADD_REPLY_RECOVERY)
            // Only the incompatible pre-assistant-grants schema may reset, after its services are safe.
            .openHelperFactory(legacyServiceTransfer(services))
            .fallbackToDestructiveMigrationFrom(true, LEGACY_RESET_VERSION)
            .build()
    }
}
