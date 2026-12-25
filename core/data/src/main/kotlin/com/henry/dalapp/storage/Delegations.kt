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
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.HostHandoffRef
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.copyTo
import com.henry.dalapp.host.hostedMediaExtension
import com.henry.dalapp.host.isHandoffImage
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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
            if (message.role != MessageRole.TOOL || message.toolName != Delegation.TOOL_NAME || message.isError ||
                message.isStreaming || message.privateToTurn || message.toolStatus != ToolOutcomeStatus.SUCCEEDED) return null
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

    internal fun phoneReceipt() = HostHandoffRef(id, receiptId, requireNotNull(HostedId.parse(targetId)).assistant, ownerId)

    /** Keep the original locator for locally received copies. Imported files are self-contained, not leases. */
    fun cardImages(): List<MessageAttachment> = if (HostedId.parse(targetId) == null) images else images.map {
        if (isGeneratedMediaPath(it.localPath)) it.copy(localPath = "") else it
    }

    /** Resolving the original on this phone does not invalidate a pending continuation. */
    internal fun sameResult(current: Delegation?): Boolean = current != null &&
        copy(images = cardImages()) == current.copy(images = current.cardImages())

    /** Portable history may keep a delivered copy, never a live request for the remote original. */
    internal fun archived(): Delegation = when {
        status.active -> copy(status = DelegationStatus.INTERRUPTED, detail = INTERRUPTED_DETAIL, images = emptyList())
        else -> copy(images = images.filter { it.localPath.isNotEmpty() })
    }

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

    @Query("""SELECT r.* FROM reply_version_messages r JOIN reply_versions v ON v.id=r.versionId
        JOIN messages q ON q.id=v.questionId WHERE q.conversationId=:owner AND r.id=:id AND v.state='${ReplyVersionRow.SUPERSEDED}'""")
    suspend fun archivedReceipt(owner: String, id: String): ReplyVersionMessageRow?

    @Query("SELECT * FROM delegations WHERE targetId GLOB :scope AND status='SUCCEEDED' AND imagesJson <> '[]'")
    suspend fun hostedImages(scope: String): List<DelegationRow>

    @Query("UPDATE delegations SET imagesJson=:images WHERE ownerId=:owner AND id=:id AND status='SUCCEEDED'")
    suspend fun updateImages(owner: String, id: String, images: String): Int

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

    private val messages = db.conversationDao()

    /** Under the repository lock. The original may have moved to a completed reply version. */
    private suspend fun committed(item: Delegation): Delegation? {
        val current = dao.find(item.ownerId, item.id)?.model() ?: return null
        if (item.receiptId != current.receiptId || item.targetId != current.targetId) return null
        val row = messages.liveToolMessages(item.ownerId, listOf(item.receiptId)).singleOrNull()?.toDomain()
            ?: dao.archivedReceipt(item.ownerId, item.receiptId)?.decode() ?: return null
        val receipt = DelegationReceipt.fromCommitted(row) ?: return null
        return current.takeIf { receipt.messageId == item.receiptId && receipt.matches(it) && receipt.matches(item) }
    }

    internal suspend fun dispatchReceipt(item: Delegation): HostHandoffRef = mutex.withLock {
        check(item.status == DelegationStatus.QUEUED && committed(item) == item)
        item.phoneReceipt()
    }

    internal suspend fun reconcile(item: Delegation, run: com.henry.dalapp.host.HostRun,
        images: List<MessageAttachment> = emptyList(),
    ) = mutex.withLock {
        require(run.id == item.id && HostedId.parse(item.targetId) != null)
        val current = committed(item)?.takeIf { it.status.active } ?: return@withLock
        val next = DelegationStatus.valueOf(run.status)
        require(images.isEmpty() || next == DelegationStatus.SUCCEEDED && images.all { it.isHandoffImage() } &&
            images.distinctBy { it.id }.size == images.size)
        if (next != current.status) dao.transition(item.id, active, next, if (next.active) "" else run.detail.take(MAX_DETAIL),
            AgentJson.encodeToString(images))
    }

    /** Resolve only a listed original. Never hold the repository lock over a network operation. */
    internal suspend fun receiveImage(item: Delegation, image: MessageAttachment, store: AttachmentStore,
        fetch: suspend (HostFileRequest) -> HostFileChunk,
    ): File {
        require(item.status == DelegationStatus.SUCCEEDED && image.isHandoffImage() && image in item.cardImages())
        val ref = item.phoneReceipt()
        suspend fun current(): Pair<Delegation, MessageAttachment> {
            val card = checkNotNull(committed(item)?.takeIf { it.status == DelegationStatus.SUCCEEDED })
            check(image in card.cardImages())
            return card to card.images.single { it.copy(localPath = "") == image }
        }
        fun resolve(file: MessageAttachment) = file.localPath.takeIf { it.isNotEmpty() }?.let(store::resolveOwned)
        mutex.withLock { resolve(current().second) }?.let { return it }
        val staged = store.createGeneratedMedia(requireNotNull(image.hostedMediaExtension()))
        var published = false
        try {
            staged.outputStream().use { output ->
                HostFileRequest(attachmentId = image.id, handoff = ref).copyTo(output, image.sizeBytes) { request ->
                    mutex.withLock { current() }
                    fetch(request)
                }
            }
            return mutex.withLock {
                val (card, original) = current()
                resolve(original)?.let { return@withLock it }
                val files = card.images.map { if (it == original) it.copy(localPath = staged.absolutePath) else it }
                withContext(NonCancellable) {
                    check(dao.updateImages(card.ownerId, card.id, AgentJson.encodeToString(files)) == 1)
                    published = true
                }
                staged
            }
        } finally {
            if (!published) staged.delete() // Cold recovery also prunes unpublished generated files.
        }
    }

    /** Uninstalling the service preserves the installation's journals. Missing from a live roster is different. */
    internal suspend fun discardRetiredImages(device: HostDevice, store: AttachmentStore) = mutex.withLock {
        if (!device.hasCurrentRoster) return@withLock
        for (row in dao.hostedImages("host:${device.serverId}:*")) {
            val key = HostedId.parse(row.targetId) ?: continue
            if (key.server != device.serverId || device.confirmsAssistant(key.assistant)) continue
            val card = row.model()
            val retained = card.images.filter { it.localPath.isNotEmpty() && store.resolveOwned(it.localPath) != null }
            if (retained.size != card.images.size) dao.updateImages(card.ownerId, card.id, AgentJson.encodeToString(retained))
        }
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
        require(images.isEmpty() || status == DelegationStatus.SUCCEEDED &&
            images.all { it.kind == AttachmentKind.IMAGE && !it.awaitingReview && it.localPath.isNotEmpty() })
        dao.transition(id, active, status, detail.take(MAX_DETAIL), AgentJson.encodeToString(images)) == 1
    }

    companion object { const val MAX_DETAIL = com.henry.dalapp.agent.MAX_DELEGATION_DETAIL }
}
