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
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updatedAt DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): ConversationEntity?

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
    version = 2,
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
        fun build(context: Context): DalappDatabase = Room.databaseBuilder(
            context.applicationContext,
            DalappDatabase::class.java,
            "dalapp.db",
        ).fallbackToDestructiveMigration(dropAllTables = true).build()
    }
}
