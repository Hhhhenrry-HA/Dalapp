package com.henry.dalapp.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updatedAt DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updatedAt DESC")
    suspend fun getAll(): List<ConversationEntity>

    @Query(
        """
        SELECT m.id AS messageId,
               m.conversationId AS conversationId,
               c.title AS conversationTitle,
               m.position AS position,
               m.role AS role,
               m.content AS content,
               m.createdAt AS createdAt
        FROM messages m
        JOIN conversations c ON c.id = m.conversationId
        WHERE m.role IN ('USER', 'ASSISTANT')
          AND m.content LIKE '%' || :query || '%' ESCAPE '\'
        ORDER BY m.createdAt DESC
        LIMIT 40
        """,
    )
    suspend fun searchMessagesByContent(query: String): List<MessageSearchHit>

    @Query("SELECT COUNT(*) FROM messages WHERE attachmentsJson LIKE '%' || :fileName || '%'")
    suspend fun countAttachmentReferences(fileName: String): Int

    @Query("SELECT * FROM conversations WHERE title LIKE '%' || :query || '%' ORDER BY updatedAt DESC LIMIT 50")
    suspend fun searchByTitle(query: String): List<ConversationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY position ASC")
    fun observeMessages(conversationId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY position ASC")
    suspend fun getMessages(conversationId: String): List<MessageEntity>

    @Query("SELECT COALESCE(MAX(position), -1) FROM messages WHERE conversationId = :conversationId")
    suspend fun maxPosition(conversationId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(entity: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(entities: List<MessageEntity>)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND position >= :fromPosition")
    suspend fun deleteFromPosition(conversationId: String, fromPosition: Int)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun clearMessages(conversationId: String)

    @Query("UPDATE messages SET translation = :translation WHERE id = :messageId")
    suspend fun updateTranslation(messageId: String, translation: String?)

    @Transaction
    suspend fun replaceMessages(conversationId: String, messages: List<MessageEntity>, updatedAt: Long) {
        clearMessages(conversationId)
        if (messages.isNotEmpty()) upsertMessages(messages)
        touchConversation(conversationId, updatedAt)
    }

    @Query("UPDATE conversations SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touchConversation(id: String, updatedAt: Long)
}

@Dao
interface ModelPresetDao {
    @Query("SELECT * FROM model_presets ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ModelPresetEntity>>

    @Query("SELECT * FROM model_presets ORDER BY updatedAt DESC")
    suspend fun getAll(): List<ModelPresetEntity>

    @Query("SELECT * FROM model_presets WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): ModelPresetEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ModelPresetEntity)

    @Query("DELETE FROM model_presets WHERE id = :id")
    suspend fun deleteById(id: String)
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

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memory_docs ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<MemoryDocEntity>>

    @Query("SELECT * FROM memory_docs WHERE path = :path LIMIT 1")
    suspend fun findByPath(path: String): MemoryDocEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(doc: MemoryDocEntity)

    @Query("DELETE FROM memory_docs WHERE path = :path")
    suspend fun deleteByPath(path: String)

    @Query(
        """
        SELECT d.* FROM memory_docs d
        JOIN memory_docs_fts f ON d.rowid = f.docid
        WHERE memory_docs_fts MATCH :ftsQuery
        ORDER BY d.updatedAt DESC
        LIMIT 20
        """,
    )
    suspend fun searchFts(ftsQuery: String): List<MemoryDocEntity>

    @Query(
        """
        SELECT * FROM memory_docs
        WHERE title LIKE '%' || :query || '%' OR body LIKE '%' || :query || '%' OR path LIKE '%' || :query || '%'
        ORDER BY updatedAt DESC
        LIMIT 20
        """,
    )
    suspend fun searchLike(query: String): List<MemoryDocEntity>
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
        ModelPresetEntity::class,
        RequestLogEntity::class,
        MemoryDocEntity::class,
        MemoryDocFtsEntity::class,
        McpServerEntity::class,
        SshEnvironmentEntity::class,
    ],
    version = 3,
    exportSchema = false,
)
abstract class DalappDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun modelPresetDao(): ModelPresetDao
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

        fun build(context: Context): DalappDatabase = Room.databaseBuilder(
            context.applicationContext,
            DalappDatabase::class.java,
            "dalapp.db",
        ).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
    }
}
