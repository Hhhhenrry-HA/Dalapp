package com.henry.dalapp.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.ResidentProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString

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
    @ColumnInfo(defaultValue = "NULL") val expressionJson: String? = null,
) {
    fun expression(): FriendExpression = decodeFriendExpression(expressionJson)
}

/** Bytes live outside conversations/personas and belong to this one local assistant. */
@Entity(
    tableName = "assistant_portraits",
    primaryKeys = ["owner", "id"],
    foreignKeys = [ForeignKey(entity = AssistantRow::class, parentColumns = ["conversationId"],
        childColumns = ["owner"], onDelete = ForeignKey.CASCADE)],
)
internal data class AssistantPortraitRow(val owner: String, val id: String, val bytes: ByteArray)

private fun decodeFriendExpression(raw: String?): FriendExpression =
    (raw?.let { AgentJson.decodeFromString<FriendExpression>(it) } ?: FriendExpression()).also {
        check(it.valid()) { "Invalid stored friend expression" }
    }

internal fun FriendExpression.storageJson(): String? {
    require(valid()) { "Invalid friend expression" }
    return if (this == FriendExpression()) null else AgentJson.encodeToString(this)
}

/** User profile shared by this installation, independent of any one assistant. */
@Entity(tableName = "assistant_home")
internal data class AssistantHomeRow(
    @PrimaryKey val singleton: Int = 0,
    val user: String,
)

data class AssistantPersona(
    val name: String,
    val identity: String,
    val soul: String,
    val expression: FriendExpression = FriendExpression(),
)

internal data class AssistantPersonaRow(
    val name: String, val identity: String, val soul: String, val expressionJson: String?,
) {
    fun persona() = AssistantPersona(name, identity, soul, decodeFriendExpression(expressionJson))
}

internal data class AssistantProfileRow(@Embedded val personaRow: AssistantPersonaRow, val user: String) {
    fun profile() = persona().let { ResidentProfile(it.name, it.identity, it.soul, user, expression = it.expression) }
    fun persona() = personaRow.persona()
}

internal data class AssistantConversationRow(
    @androidx.room.Embedded val conversation: ConversationEntity,
    val isAssistant: Boolean,
)

private const val ASSISTANT_PERSONA_COLUMNS = "c.title AS name, a.identity, a.soul, a.expressionJson"
private const val ASSISTANT_PERSONA_FROM = "FROM local_assistants a JOIN conversations c ON a.conversationId = c.id"
private const val ASSISTANT_PERSONA_QUERY = "SELECT $ASSISTANT_PERSONA_COLUMNS $ASSISTANT_PERSONA_FROM WHERE a.conversationId = :id"
private const val ASSISTANT_PROFILE_QUERY = "SELECT $ASSISTANT_PERSONA_COLUMNS, h.user $ASSISTANT_PERSONA_FROM " +
    "JOIN assistant_home h ON h.singleton = 0 WHERE a.conversationId = :id"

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

    @Query(ASSISTANT_PROFILE_QUERY)
    suspend fun profile(id: String): AssistantProfileRow?

    @Query(ASSISTANT_PERSONA_QUERY)
    suspend fun persona(id: String): AssistantPersonaRow?

    @Query(ASSISTANT_PERSONA_QUERY)
    fun observePersona(id: String): Flow<AssistantPersonaRow?>

    @Query(ASSISTANT_PROFILE_QUERY)
    fun observeProfile(id: String): Flow<AssistantProfileRow?>

    @Query("SELECT bytes FROM assistant_portraits WHERE owner = :owner AND id = :id")
    suspend fun portrait(owner: String, id: String): ByteArray?

    @Upsert suspend fun savePortrait(row: AssistantPortraitRow)

    @Query("DELETE FROM assistant_portraits WHERE owner = :owner AND id NOT IN (:keep)")
    suspend fun removeOtherPortraits(owner: String, keep: List<String>)

    @Query("DELETE FROM assistant_portraits WHERE owner = :owner")
    suspend fun removePortraits(owner: String)
}

internal fun validateAssistantName(name: String): String = name.trim().also {
    require(ResidentProfile.validName(name)) { "Invalid assistant name" }
}
