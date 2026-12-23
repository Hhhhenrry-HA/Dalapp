package com.henry.dalapp.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.henry.dalapp.agent.ResidentProfile
import kotlinx.coroutines.flow.Flow

/** The conversation is the assistant's public identity. memoryKey identifies its local file root. */
@Entity(
    tableName = "local_assistants",
    foreignKeys = [ForeignKey(entity = ConversationEntity::class, parentColumns = ["id"],
        childColumns = ["conversationId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["memoryKey"], unique = true)],
)
internal data class AssistantRow(
    @PrimaryKey val conversationId: String,
    val identity: String,
    val soul: String,
    val memoryKey: String,
)

/** User profile shared by this installation, independent of any one assistant. */
@Entity(tableName = "assistant_home")
internal data class AssistantHomeRow(
    @PrimaryKey val singleton: Int = 0,
    val user: String,
)

data class AssistantPersona(val name: String, val identity: String, val soul: String)

internal data class AssistantProfileRow(val name: String, val identity: String, val soul: String, val user: String) {
    fun profile() = ResidentProfile(name = name, identity = identity, soul = soul, user = user)
    fun persona() = AssistantPersona(name, identity, soul)
}

internal data class AssistantConversationRow(
    @androidx.room.Embedded val conversation: ConversationEntity,
    val isAssistant: Boolean,
)

private const val ASSISTANT_PERSONA_QUERY = """SELECT c.title AS name, a.identity, a.soul
    FROM local_assistants a JOIN conversations c ON a.conversationId = c.id WHERE a.conversationId = :id"""

@Dao
internal interface AssistantDao {
    @Query("""SELECT c.* FROM conversations c JOIN local_assistants a ON a.conversationId = c.id
        ORDER BY c.updatedAt DESC, c.id""")
    fun observeConversations(): Flow<List<ConversationEntity>>

    /** Legacy seed read only before the installation has a saved sidebar order. */
    @Query("SELECT c.* FROM conversations c JOIN local_assistants a ON a.conversationId = c.id")
    suspend fun sidebarSeedRows(): List<ConversationEntity>

    @Query("""SELECT c.*, a.conversationId IS NOT NULL AS isAssistant FROM conversations c
        LEFT JOIN local_assistants a ON a.conversationId = c.id WHERE c.id = :id
        AND (a.conversationId IS NOT NULL OR c.journalHomeKey IS NOT NULL)""")
    suspend fun conversation(id: String): AssistantConversationRow?

    @Query("SELECT * FROM conversations WHERE id = :id AND journalHomeKey IS NOT NULL")
    fun observeJournal(id: String): Flow<ConversationEntity?>

    @Query("SELECT memoryKey FROM local_assistants WHERE conversationId = :id")
    fun observeMemoryKey(id: String): Flow<String?>
    @Query("SELECT * FROM local_assistants WHERE conversationId = :id")
    suspend fun find(id: String): AssistantRow?

    @Query("SELECT a.* FROM local_assistants a JOIN conversations c ON c.id = a.conversationId ORDER BY c.createdAt, c.id")
    suspend fun all(): List<AssistantRow>

    @Insert suspend fun insert(row: AssistantRow)
    @Upsert suspend fun update(row: AssistantRow)

    @Query("SELECT * FROM assistant_home WHERE singleton = 0")
    suspend fun home(): AssistantHomeRow?

    @Query("SELECT user FROM assistant_home WHERE singleton = 0")
    fun observeHomeUser(): Flow<String?>

    @Upsert suspend fun saveHome(row: AssistantHomeRow)

    @Query("""SELECT c.title AS name, a.identity, a.soul, h.user
        FROM local_assistants a JOIN conversations c ON c.id = a.conversationId
        JOIN assistant_home h ON h.singleton = 0 WHERE a.conversationId = :id""")
    suspend fun profile(id: String): AssistantProfileRow?

    @Query(ASSISTANT_PERSONA_QUERY)
    suspend fun persona(id: String): AssistantPersona?

    @Query(ASSISTANT_PERSONA_QUERY)
    fun observePersona(id: String): Flow<AssistantPersona?>

    @Query("""SELECT c.title AS name, a.identity, a.soul, h.user
        FROM local_assistants a JOIN conversations c ON c.id = a.conversationId
        JOIN assistant_home h ON h.singleton = 0 WHERE a.conversationId = :id""")
    fun observeProfile(id: String): Flow<AssistantProfileRow?>
}

internal fun validateAssistantName(name: String): String = name.trim().also {
    require(ResidentProfile.validName(name)) { "Invalid assistant name" }
}
