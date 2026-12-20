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
import com.henry.dalapp.agent.DelegationHandoff
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolReceipts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The immutable receipt travels with the batch, even when that reply becomes an old version. */
data class DelegationReceipt(
    val messageId: String, val id: String, val assistantId: String, val assistant: String, val title: String,
    val resumeOnCompletion: Boolean = false,
) {
    fun matches(item: Delegation): Boolean = item.id == id && item.targetId == assistantId &&
        item.targetName == assistant && item.title == title

    companion object {
        /** Each transcript or archived version is an independent tool-call namespace. */
        internal fun paired(history: List<AgentMessage>): Sequence<DelegationReceipt> {
            val receipts = ToolReceipts(history)
            return history.asSequence().filter { it.role == MessageRole.ASSISTANT }.flatMap { batch ->
                batch.toolCalls.asSequence().mapNotNull { call -> from(call, receipts[batch.id][call.id]) }
            }
        }

        fun from(call: ToolCall?, message: AgentMessage?): DelegationReceipt? =
            if (call?.name == Delegation.TOOL_NAME && message != null) fromCommitted(message) else null

        /** Only call on a tool receipt already paired with its accepted handoff. */
        fun fromCommitted(message: AgentMessage): DelegationReceipt? {
            if (message.role != MessageRole.TOOL || message.toolName != Delegation.TOOL_NAME ||
                message.toolStatus != ToolOutcomeStatus.SUCCEEDED) return null
            val fields = try { AgentJson.parseToJsonElement(message.content) as? JsonObject }
                catch (_: IllegalArgumentException) { null } ?: return null
            if (fields["ok"] != JsonPrimitive(true)) return null
            fun required(name: String) = (fields[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
            return DelegationReceipt(message.id, required("id") ?: return null, required("targetId") ?: return null,
                required("targetName") ?: return null, required("title") ?: return null, fields[com.henry.dalapp.agent.RESUME_ON_COMPLETION] == JsonPrimitive(true))
        }
    }
}

/** One entry per accepted handoff. Never persist prompts, configuration or runnable commands here. */
@Serializable
enum class DelegationStatus {
    QUEUED, RUNNING, APPROVAL, SUCCEEDED, FAILED, INTERRUPTED, STOPPED;
    val active get() = this == QUEUED || this == RUNNING || this == APPROVAL
}

@Serializable
data class Delegation(
    val id: String,
    val ownerId: String,
    val targetId: String,
    val targetName: String,
    val title: String,
    val status: DelegationStatus,
    val detail: String = "",
    val images: List<MessageAttachment> = emptyList(),
    val receiptId: String = "",
) {
    companion object { const val TOOL_NAME = com.henry.dalapp.agent.DELEGATE_TASK_TOOL }

    fun phoneSource(issuer: String) = com.henry.dalapp.agent.DelegationSource(
        id, ownerId, issuer, com.henry.dalapp.agent.DelegationDevice.PHONE,
    )

    fun handoff() = DelegationHandoff(id, ownerId, targetId, targetName, title, status.name, detail)

    internal fun archived(): Delegation = if (!status.active) this else
        copy(status = DelegationStatus.INTERRUPTED, detail = INTERRUPTED_DETAIL)

    internal fun row() = DelegationRow(id, ownerId, targetId, targetName, title, status, detail,
        AgentJson.encodeToString(images), receiptId)
}

private const val INTERRUPTED_DETAIL = "上次委托已中断，请核对进度，操作不会自动重做。"

@Entity(
    tableName = "delegations",
    // The recipient is historical attribution, not an owner of the returned answer.
    foreignKeys = [
        ForeignKey(entity = AssistantRow::class, parentColumns = ["conversationId"], childColumns = ["ownerId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("ownerId"), Index(value = ["receiptId"], unique = true)],
)
internal data class DelegationRow(
    @PrimaryKey val id: String,
    val ownerId: String,
    val targetId: String,
    val targetName: String,
    val title: String,
    val status: DelegationStatus,
    val detail: String,
    val imagesJson: String,
    val receiptId: String,
) {
    fun model() = Delegation(id, ownerId, targetId, targetName, title, status, detail,
        AgentJson.decodeFromString<List<MessageAttachment>>(imagesJson), receiptId)
}

@Dao
internal interface DelegationDao {
    @Insert suspend fun insert(row: DelegationRow)

    @Query("SELECT * FROM delegations")
    suspend fun all(): List<DelegationRow>

    @Query("SELECT * FROM delegations WHERE ownerId=:owner")
    fun observe(owner: String): Flow<List<DelegationRow>>

    @Query("SELECT * FROM delegations WHERE ownerId=:owner AND id IN (:ids)")
    fun observe(owner: String, ids: List<String>): Flow<List<DelegationRow>>

    @Query("SELECT * FROM delegations WHERE ownerId=:owner AND id=:id")
    suspend fun find(owner: String, id: String): DelegationRow?

    @Query("UPDATE delegations SET status=:next, detail=:detail, imagesJson=:images WHERE id=:id AND status IN (:from)")
    suspend fun transition(id: String, from: List<DelegationStatus>, next: DelegationStatus, detail: String, images: String = "[]"): Int

    @Query("SELECT EXISTS(SELECT 1 FROM delegations WHERE (ownerId=:assistant OR targetId=:assistant) AND status IN (:active))")
    suspend fun involves(assistant: String, active: List<DelegationStatus>): Boolean

    @Query("SELECT * FROM delegations WHERE ownerId=:owner")
    suspend fun owned(owner: String): List<DelegationRow>

    @Query("""
        SELECT d.* FROM delegations d JOIN messages m ON m.id=d.receiptId AND m.conversationId=d.ownerId
        WHERE d.ownerId=:owner AND m.role='TOOL' AND d.status NOT IN (:active) AND NOT EXISTS (
            SELECT 1 FROM messages delivered WHERE delivered.conversationId=d.ownerId
                AND delivered.id=(:resultPrefix || d.id)
        ) ORDER BY m.position, d.id
    """)
    suspend fun undeliveredResults(owner: String, active: List<DelegationStatus>, resultPrefix: String): List<DelegationRow>

    @Query("SELECT COUNT(*) FROM delegations WHERE imagesJson LIKE '%' || :fileName || '%'")
    suspend fun countImageReferences(fileName: String): Int

    @Query("DELETE FROM delegations WHERE ownerId=:owner AND id=:id")
    suspend fun remove(owner: String, id: String)

    @Query("UPDATE delegations SET status=:next, detail=:detail WHERE status IN (:active) AND targetId NOT GLOB 'host:*'")
    suspend fun interrupt(active: List<DelegationStatus>, next: DelegationStatus, detail: String)

    @Query("SELECT * FROM delegations WHERE status IN (:active) AND targetId GLOB 'host:*'")
    suspend fun outstanding(active: List<DelegationStatus>): List<DelegationRow>

    @Query("DELETE FROM delegations WHERE ownerId=:id")
    suspend fun forget(id: String)
}

/** The caller's tool receipt is immutable. Only this projection changes as the recipient works. */
class DelegationStore internal constructor(db: DalappDatabase, private val mutex: Mutex) {
    private val dao = db.delegationDao()
    private val assistants = db.assistantDao()
    private val active = DelegationStatus.entries.filter { it.active }
    private var recovered = false

    suspend fun recover() = mutex.withLock {
        if (!recovered) {
            dao.interrupt(active, DelegationStatus.INTERRUPTED, INTERRUPTED_DETAIL)
            recovered = true
        }
    }

    fun observe(owner: String): Flow<Map<String, Delegation>> = dao.observe(owner).map { rows ->
        rows.associate { it.id to it.model() }
    }

    fun observe(owner: String, ids: Set<String>): Flow<Map<String, Delegation>> =
        if (ids.isEmpty()) flowOf(emptyMap()) else combine(ids.chunked(256).map { dao.observe(owner, it) }) { parts ->
            parts.asSequence().flatten().associate { it.id to it.model() }
        }

    /** The caller holds the repository write lock through removal. */
    internal suspend fun involves(assistant: String): Boolean = dao.involves(assistant, active)

    suspend fun find(owner: String, id: String): Delegation? = dao.find(owner, id)?.model()

    /** Called under the history write transaction; the event itself is the delivery marker. */
    internal suspend fun undeliveredResults(owner: String): List<Delegation> =
        dao.undeliveredResults(owner, active, com.henry.dalapp.agent.delegationResultId("")).map { it.model() }

    /** Called by appendMessage inside the issuer's receipt transaction, under the repository lock. */
    internal suspend fun enqueue(item: Delegation, receiptId: String) {
        check(recovered)
        require(item.ownerId != item.targetId && item.status == DelegationStatus.QUEUED)
        require(item.detail.isEmpty() && item.images.isEmpty() && item.receiptId.isEmpty())
        check(com.henry.dalapp.host.HostedId.parse(item.targetId) != null || assistants.find(item.targetId) != null)
        dao.insert(item.copy(receiptId = receiptId).row())
    }

    internal suspend fun outstanding() = dao.outstanding(active).map { it.model() }

    internal suspend fun reconcile(item: Delegation, run: com.henry.dalapp.host.HostRun) = mutex.withLock {
        require(run.id == item.id && com.henry.dalapp.host.HostedId.parse(item.targetId) != null)
        val current = dao.find(item.ownerId, item.id) ?: return@withLock
        if (current.targetId != item.targetId || !current.status.active) return@withLock
        val next = DelegationStatus.valueOf(run.status)
        if (next != current.status) dao.transition(item.id, active, next, if (next.active) "" else run.detail.take(MAX_DETAIL))
    }

    suspend fun start(id: String): Boolean = mutex.withLock {
        dao.transition(id, listOf(DelegationStatus.QUEUED), DelegationStatus.RUNNING, "") == 1
    }

    suspend fun approval(id: String, waiting: Boolean) = mutex.withLock {
        val from = if (waiting) DelegationStatus.RUNNING else DelegationStatus.APPROVAL
        val next = if (waiting) DelegationStatus.APPROVAL else DelegationStatus.RUNNING
        check(dao.transition(id, listOf(from), next, "") == 1)
    }

    suspend fun finish(id: String, status: DelegationStatus, detail: String,
                       images: List<MessageAttachment> = emptyList()): Boolean = mutex.withLock {
        require(!status.active)
        require(images.isEmpty() || (status == DelegationStatus.SUCCEEDED && images.all { it.kind == AttachmentKind.IMAGE }))
        dao.transition(id, active, status, detail.take(MAX_DETAIL), AgentJson.encodeToString(images)) == 1
    }

    companion object { const val MAX_DETAIL = com.henry.dalapp.agent.MAX_DELEGATION_DETAIL }
}
