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
import com.henry.dalapp.agent.ModelListAuth
import com.henry.dalapp.tasks.TaskDao
import com.henry.dalapp.tasks.TaskRow
import com.henry.dalapp.tasks.TaskRunRow
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updatedAt DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updatedAt DESC")
    suspend fun getAll(): List<ConversationEntity>

    // The serialized tool name only widens the candidate set; search text is never matched against JSON.
    @Query(
        """
        SELECT m.id AS messageId, m.conversationId, c.title AS conversationTitle,
               m.position, m.role, m.content, m.createdAt, m.toolCallsJson
        FROM messages m
        JOIN conversations c ON c.id = m.conversationId
        WHERE m.role IN ('USER', 'ASSISTANT')
          AND (:beforeTime IS NULL OR m.createdAt < :beforeTime OR
               (m.createdAt = :beforeTime AND m.id < :beforeId))
          AND (
              m.content LIKE '%' || :query || '%' ESCAPE '\'
              OR (m.role = 'ASSISTANT' AND instr(m.toolCallsJson, :deliveryTool) > 0)
          )
        ORDER BY m.createdAt DESC, m.id DESC
        LIMIT :pageSize
        """,
    )
    suspend fun searchMessagePage(
        query: String, deliveryTool: String, beforeTime: Long?, beforeId: String?, pageSize: Int,
    ): List<MessageSearchCandidate>

    @Query(
        """
        SELECT a.id AS assistantId, n.id, n.position, n.role,
               CASE WHEN n.role = 'NOTICE' THEN n.content ELSE '' END AS content,
               n.toolCallsJson, n.toolCallId, n.toolName, n.toolStatus
        FROM messages a JOIN messages n ON (
            n.id IN (SELECT p.id FROM messages p
                     WHERE p.conversationId = a.conversationId AND p.position < a.position
                     ORDER BY p.position DESC LIMIT 3)
            OR n.id IN (SELECT p.id FROM messages p
                        WHERE p.conversationId = a.conversationId AND p.position > a.position
                        ORDER BY p.position ASC LIMIT 3)
        )
        WHERE a.id IN (:assistantIds)
        """,
    )
    suspend fun searchPreludeNeighbors(assistantIds: List<String>): List<MessageSearchNeighbor>

    // Bound each batch by its next non-notice message other than a receipt. Never load tool output here.
    @Query(
        """
        SELECT a.id AS assistantId, r.id, r.position, r.role, '' AS content,
               r.toolCallsJson, r.toolCallId, r.toolName, r.toolStatus
        FROM messages a JOIN messages r ON r.conversationId = a.conversationId
        WHERE a.id IN (:assistantIds) AND r.role = 'TOOL' AND r.position > a.position
          AND r.position < COALESCE((
              SELECT MIN(b.position) FROM messages b
              WHERE b.conversationId = a.conversationId AND b.position > a.position
                AND b.role IN ('USER', 'ASSISTANT', 'CHECKPOINT')
          ), 9223372036854775807)
        ORDER BY a.id, r.position
        """,
    )
    suspend fun searchDeliveryReceipts(assistantIds: List<String>): List<MessageSearchNeighbor>

    @Query("SELECT COUNT(*) FROM messages WHERE attachmentsJson LIKE '%' || :fileName || '%'")
    suspend fun countAttachmentReferences(fileName: String): Int

    @Query("SELECT * FROM conversations WHERE title LIKE '%' || :query || '%' ORDER BY updatedAt DESC LIMIT 50")
    suspend fun searchByTitle(query: String): List<ConversationEntity>

    @Upsert
    suspend fun upsert(entity: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY position ASC")
    fun observeMessages(conversationId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY position ASC")
    suspend fun getMessages(conversationId: String): List<MessageEntity>

    @Query("""
        SELECT * FROM messages WHERE conversationId = :id AND position >= (
            SELECT MAX(position) FROM messages WHERE conversationId = :id AND role = 'USER'
        ) ORDER BY position
    """)
    suspend fun latestTurn(id: String): List<MessageEntity>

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
interface ProviderProfileDao {
    @Query("SELECT * FROM provider_profiles ORDER BY updatedAt DESC")
    fun observeProfiles(): Flow<List<ProviderProfileEntity>>

    @Query("SELECT * FROM provider_models ORDER BY sortOrder ASC, displayName ASC")
    fun observeModels(): Flow<List<ProviderModelEntity>>

    @Query("SELECT * FROM provider_profiles ORDER BY updatedAt DESC")
    suspend fun getProfiles(): List<ProviderProfileEntity>

    @Query("SELECT * FROM provider_models ORDER BY sortOrder ASC, displayName ASC")
    suspend fun getModels(): List<ProviderModelEntity>

    @Query("SELECT * FROM provider_profiles WHERE id = :id LIMIT 1")
    suspend fun findProfileById(id: String): ProviderProfileEntity?

    @Query("SELECT * FROM provider_models WHERE id = :id LIMIT 1")
    suspend fun findModelById(id: String): ProviderModelEntity?

    @Query("SELECT * FROM provider_models WHERE profileId = :profileId ORDER BY sortOrder ASC, displayName ASC")
    suspend fun getModelsForProfile(profileId: String): List<ProviderModelEntity>

    @Upsert
    suspend fun upsertProfile(entity: ProviderProfileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertModel(entity: ProviderModelEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertModels(entities: List<ProviderModelEntity>)

    @Query("DELETE FROM provider_models WHERE profileId = :profileId")
    suspend fun deleteModelsForProfile(profileId: String)

    @Query("DELETE FROM provider_models WHERE id = :id")
    suspend fun deleteModelById(id: String)

    @Query("DELETE FROM provider_profiles WHERE id = :id")
    suspend fun deleteProfileById(id: String)

    @Transaction
    suspend fun saveProfileWithModels(profile: ProviderProfileEntity, models: List<ProviderModelEntity>) {
        upsertProfile(profile)
        deleteModelsForProfile(profile.id)
        if (models.isNotEmpty()) {
            upsertModels(models)
        }
    }
}

@Dao
interface RequestLogDao {
    @Query("SELECT * FROM request_logs ORDER BY createdAt DESC LIMIT 200")
    fun observeRecent(): Flow<List<RequestLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: RequestLogEntity)

    @Query("DELETE FROM request_logs WHERE id NOT IN (SELECT id FROM request_logs ORDER BY createdAt DESC LIMIT 200)")
    suspend fun trimToLatest200()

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
    fun observeInvalidations(scope: String = ""): Flow<Boolean>

    // Room's query Flow emits on table invalidation even when the flag's value is unchanged.
    fun observeAll(scope: String = ""): Flow<List<MemoryDocEntity>> = observeInvalidations(scope).map { getAll(scope) }

    @Query("SELECT $MEMORY_READ_COLUMNS FROM memory_docs d WHERE d.scope = :scope ORDER BY d.updatedAt DESC")
    suspend fun getReadRows(scope: String = ""): List<MemoryReadRow>

    @Transaction
    suspend fun getAll(scope: String = ""): List<MemoryDocEntity> = getReadRows(scope).map { readDocument(it) }

    @Query("SELECT $MEMORY_READ_COLUMNS FROM memory_docs d WHERE d.scope = :scope AND d.path = :path LIMIT 1")
    suspend fun findReadRow(path: String, scope: String = ""): MemoryReadRow?

    @Transaction
    suspend fun findByPath(path: String, scope: String = ""): MemoryDocEntity? = findReadRow(path, scope)?.let { readDocument(it) }

    @Query("SELECT rowid FROM memory_docs WHERE scope = :scope AND path = :path LIMIT 1")
    suspend fun findRowIdByPath(path: String, scope: String = ""): Long?

    @Query(
        """
        SELECT ifnull(substr($MEMORY_TITLE_BYTES, :start, $MEMORY_CHUNK_BYTES), x'') AS title,
               ifnull(substr($MEMORY_BODY_BYTES, :start, $MEMORY_CHUNK_BYTES), x'') AS body
        FROM memory_docs d WHERE d.rowid = :rowid
        """,
    )
    suspend fun readChunks(rowid: Long, start: Int): MemoryReadChunks

    // Called inside the read transaction so all chunks describe the same row version.
    private suspend fun readDocument(row: MemoryReadRow): MemoryDocEntity {
        val title = if (row.title.size == row.titleSize) row.title else row.title.copyOf(row.titleSize)
        val body = if (row.body.size == row.bodySize) row.body else row.body.copyOf(row.bodySize)
        for (offset in MEMORY_CHUNK_BYTES until maxOf(title.size, body.size) step MEMORY_CHUNK_BYTES) {
            val chunks = readChunks(row.rowid, offset + 1) // SQLite substr uses a one-based byte offset for blobs.
            if (offset < title.size) chunks.title.copyInto(title, offset)
            if (offset < body.size) chunks.body.copyInto(body, offset)
        }
        return MemoryDocEntity(row.rowid, row.path, title.decodeToString(), body.decodeToString(), row.updatedAt, row.scope)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(doc: MemoryDocEntity)

    @Query("DELETE FROM memory_docs WHERE scope = :scope AND path = :path")
    suspend fun deleteByPath(path: String, scope: String = "")

    @Query("DELETE FROM memory_docs WHERE scope = :scope")
    suspend fun deleteScope(scope: String)

    @Transaction
    suspend fun applyDocumentChanges(removed: List<String>, documents: List<MemoryDocEntity>, scope: String = "") {
        for (path in removed) deleteByPath(path, scope)
        for (document in documents) upsert(document.copy(scope = scope))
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
    suspend fun searchFtsRows(ftsQuery: String, scope: String = ""): List<MemoryReadRow>

    @Transaction
    suspend fun searchFts(ftsQuery: String, scope: String = ""): List<MemoryDocEntity> = searchFtsRows(ftsQuery, scope).map { readDocument(it) }

    @Query(
        """
        SELECT $MEMORY_READ_COLUMNS FROM memory_docs d
        WHERE d.scope = :scope AND (d.title LIKE '%' || :query || '%' OR d.body LIKE '%' || :query || '%' OR d.path LIKE '%' || :query || '%')
        ORDER BY d.updatedAt DESC
        LIMIT 20
        """,
    )
    suspend fun searchLikeRows(query: String, scope: String = ""): List<MemoryReadRow>

    @Transaction
    suspend fun searchLike(query: String, scope: String = ""): List<MemoryDocEntity> = searchLikeRows(query, scope).map { readDocument(it) }

    @Transaction
    suspend fun search(ftsQuery: String?, query: String, scope: String = ""): List<MemoryDocEntity> {
        val ftsHits = try {
            if (ftsQuery == null) emptyList() else searchFtsRows(ftsQuery, scope)
        } catch (_: SQLiteException) {
            emptyList() // LIKE still supports punctuation and fragments outside the FTS tokenizer.
        }
        return (ftsHits + searchLikeRows(query, scope)).distinctBy { it.path }.map { readDocument(it) }
    }
}

@Dao
interface McpServerDao {
    @Query("SELECT * FROM mcp_servers ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<McpServerEntity>>

    @Query("SELECT * FROM mcp_servers ORDER BY updatedAt DESC")
    suspend fun getAll(): List<McpServerEntity>

    @Query("SELECT * FROM mcp_servers WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): McpServerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: McpServerEntity)

    @Query("DELETE FROM mcp_servers WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface SshEnvironmentDao {
    @Query("SELECT * FROM ssh_environments ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<SshEnvironmentEntity>>

    @Query("SELECT * FROM ssh_environments ORDER BY updatedAt DESC")
    suspend fun getAll(): List<SshEnvironmentEntity>

    @Query("SELECT * FROM ssh_environments WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): SshEnvironmentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SshEnvironmentEntity)

    @Query("DELETE FROM ssh_environments WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        ProviderProfileEntity::class,
        ProviderModelEntity::class,
        RequestLogEntity::class,
        MemoryDocEntity::class,
        MemoryDocFtsEntity::class,
        McpServerEntity::class,
        SshEnvironmentEntity::class,
        DraftRow::class, ReadingMark::class, InflightRow::class,
        ReplyVersionRow::class, ReplyVersionMessageRow::class,
        TaskRow::class, TaskRunRow::class,
        AssistantRow::class, AssistantHomeRow::class, DelegationRow::class,
    ],
    version = 10,
    exportSchema = false,
)
abstract class DalappDatabase : RoomDatabase() {
    internal abstract fun localChatDao(): LocalChatDao
    internal abstract fun replyVersionDao(): ReplyVersionDao
    internal abstract fun taskDao(): TaskDao
    internal abstract fun assistantDao(): AssistantDao
    internal abstract fun delegationDao(): DelegationDao
    abstract fun conversationDao(): ConversationDao
    abstract fun providerProfileDao(): ProviderProfileDao
    abstract fun requestLogDao(): RequestLogDao
    abstract fun memoryDao(): MemoryDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun sshEnvironmentDao(): SshEnvironmentDao

    companion object {
        /** Milestone 1 → 2：新增 MCP 与 SSH 表；把明文落库的模型 API Key 一次性改为 Keystore 加密。 */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `mcp_servers` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `url` TEXT NOT NULL, " +
                        "`encryptedHeadersJson` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `ssh_environments` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `host` TEXT NOT NULL, " +
                        "`port` INTEGER NOT NULL, `username` TEXT NOT NULL, `authType` TEXT NOT NULL, `encryptedPassword` TEXT NOT NULL, " +
                        "`encryptedPrivateKeyPem` TEXT NOT NULL, `encryptedPassphrase` TEXT NOT NULL, `remoteRootDir` TEXT NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
                val plainKeys = ArrayList<Pair<String, String>>()
                db.query("SELECT id, apiKey FROM model_presets").use { c ->
                    while (c.moveToNext()) plainKeys.add(c.getString(0) to c.getString(1))
                }
                for ((id, key) in plainKeys) {
                    db.execSQL("UPDATE model_presets SET apiKey = ? WHERE id = ?", arrayOf<Any>(SecretCipher.encrypt(key), id))
                }
            }
        }

        /** Milestone 2 → 3：消息新增附件列。 */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `attachmentsJson` TEXT NOT NULL DEFAULT '[]'")
            }
        }

        /**
         * 3 → 4：由平级 `model_presets` 升级为「供应商预设（协议 + URL）→ 多模型元数据」两级结构。
         * 按 (provider, baseUrl, apiKey) 归组，保留原 model_presets.id 作为 provider_models.id，
         * 确保已有对话的 presetId 与默认活跃模型无缝衔接。
         */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `provider_profiles` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `provider` TEXT NOT NULL, " +
                        "`baseUrl` TEXT NOT NULL, `apiKey` TEXT NOT NULL, `modelListAuth` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `provider_models` (" +
                        "`id` TEXT NOT NULL, `profileId` TEXT NOT NULL, `modelId` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, `contextLength` INTEGER NOT NULL, `maxOutputTokens` INTEGER NOT NULL, " +
                        "`supportsVision` INTEGER NOT NULL, `supportsReasoning` INTEGER NOT NULL, `supportsTools` INTEGER NOT NULL, " +
                        "`reasoningLevel` TEXT NOT NULL, `temperature` REAL, `sortOrder` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`profileId`) REFERENCES `provider_profiles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_provider_models_profileId_sortOrder` " +
                        "ON `provider_models` (`profileId`, `sortOrder`)",
                )

                val profileByGroupKey = LinkedHashMap<String, String>()
                val orderByProfile = HashMap<String, Int>()
                db.query(
                    "SELECT id, name, provider, baseUrl, apiKey, model, contextLength, maxOutputTokens, " +
                        "supportsReasoning, reasoningLevel, temperature, updatedAt FROM model_presets ORDER BY updatedAt DESC",
                ).use { c ->
                    while (c.moveToNext()) {
                        val oldId = c.getString(0)
                        val oldName = c.getString(1)
                        val provider = c.getString(2)
                        val baseUrl = c.getString(3)
                        val apiKeyEnc = c.getString(4)
                        val modelId = c.getString(5)
                        val contextLength = c.getInt(6)
                        val maxOutputTokens = c.getInt(7)
                        val supportsReasoning = c.getInt(8)
                        val reasoningLevel = c.getString(9)
                        val temperature: Any? = if (c.isNull(10)) null else c.getDouble(10)
                        val updatedAt = c.getLong(11)

                        // AES-GCM 每次加密都会生成随机 IV，必须按解密后的明文做归组键（落库仍保留原密文 apiKeyEnc）
                        val plainApiKey = SecretCipher.decrypt(apiKeyEnc)
                        val groupKey = "$provider\u0000${baseUrl.trim().trimEnd('/')}\u0000$plainApiKey"
                        val profileId = profileByGroupKey.getOrPut(groupKey) {
                            val newProfileId = java.util.UUID.randomUUID().toString()
                            val profileName = oldName.trim().ifBlank { provider }
                            db.execSQL(
                                "INSERT INTO `provider_profiles` (`id`, `name`, `provider`, `baseUrl`, `apiKey`, `modelListAuth`, `updatedAt`) " +
                                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                                arrayOf<Any>(newProfileId, profileName, provider, baseUrl, apiKeyEnc, ModelListAuth.BEARER.name, updatedAt),
                            )
                            newProfileId
                        }
                        val sortOrder = orderByProfile.getOrDefault(profileId, 0)
                        orderByProfile[profileId] = sortOrder + 1
                        val visionInt = if (com.henry.dalapp.agent.ModelCapabilitiesInference.inferVision(modelId.lowercase())) 1 else 0
                        db.execSQL(
                            "INSERT INTO `provider_models` (" +
                                "`id`, `profileId`, `modelId`, `displayName`, `contextLength`, `maxOutputTokens`, " +
                                "`supportsVision`, `supportsReasoning`, `supportsTools`, `reasoningLevel`, `temperature`, `sortOrder`" +
                                ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)",
                            arrayOf<Any?>(
                                oldId,
                                profileId,
                                modelId,
                                oldName.ifBlank { modelId },
                                contextLength,
                                maxOutputTokens,
                                visionInt,
                                supportsReasoning,
                                reasoningLevel,
                                temperature,
                                sortOrder,
                            ),
                        )
                    }
                }
                db.execSQL("DROP TABLE IF EXISTS `model_presets`")
            }
        }

        private val compactionMigration = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN compactionJson TEXT")
            }
        }

        internal val sshApprovalMigration = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE ssh_environments ADD COLUMN assistantHostKey TEXT")
            }
        }

        internal val scheduledTaskMigration = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE scheduled_tasks (
                    id TEXT NOT NULL PRIMARY KEY, revision TEXT NOT NULL, specJson TEXT NOT NULL,
                    nextAt INTEGER, manualAt INTEGER, baseline TEXT, conversationId TEXT,
                    FOREIGN KEY(conversationId) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE SET NULL)
                """)
                db.execSQL("CREATE UNIQUE INDEX index_scheduled_tasks_conversationId ON scheduled_tasks (conversationId)")
                db.execSQL("""CREATE TABLE task_runs (
                    id TEXT NOT NULL PRIMARY KEY, taskId TEXT NOT NULL, title TEXT NOT NULL, startedAt INTEGER NOT NULL,
                    status TEXT NOT NULL, conversationId TEXT, detail TEXT NOT NULL, finishedAt INTEGER, cursor TEXT, pendingNotice TEXT,
                    FOREIGN KEY(taskId) REFERENCES scheduled_tasks(id) ON UPDATE NO ACTION ON DELETE CASCADE,
                    FOREIGN KEY(conversationId) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE SET NULL)
                """)
                db.execSQL("CREATE INDEX index_task_runs_taskId_status ON task_runs (taskId, status)")
                db.execSQL("CREATE INDEX index_task_runs_conversationId ON task_runs (conversationId)")
                db.execSQL("CREATE INDEX index_task_runs_startedAt_id ON task_runs (startedAt, id)")
            }
        }

        internal val assistantMigration = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE local_assistants (
                    conversationId TEXT NOT NULL PRIMARY KEY, identity TEXT NOT NULL, soul TEXT NOT NULL, memoryKey TEXT NOT NULL,
                    FOREIGN KEY(conversationId) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)
                """)
                db.execSQL("CREATE UNIQUE INDEX index_local_assistants_memoryKey ON local_assistants(memoryKey)")
                db.execSQL("CREATE TABLE assistant_home (singleton INTEGER NOT NULL PRIMARY KEY, user TEXT NOT NULL, seededId TEXT, legacyCleanupPending INTEGER NOT NULL)")
                db.execSQL("ALTER TABLE memory_docs ADD COLUMN scope TEXT NOT NULL DEFAULT ''")
                db.execSQL("CREATE INDEX index_memory_docs_scope_path ON memory_docs(scope, path)")
                createDelegations(db)
            }
        }

        fun build(context: Context): DalappDatabase = Room.databaseBuilder(
            context.applicationContext,
            DalappDatabase::class.java,
            "dalapp.db",
        ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, localChatMigration, replyVersionMigration,
            compactionMigration, sshApprovalMigration, scheduledTaskMigration, assistantMigration).build()
    }
}
