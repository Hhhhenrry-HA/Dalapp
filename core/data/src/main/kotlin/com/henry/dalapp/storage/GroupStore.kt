package com.henry.dalapp.storage

import androidx.room.withTransaction
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.agent.GroupHistory
import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupTurn
import com.henry.dalapp.agent.isGroupFileSnapshot
import com.henry.dalapp.agent.isValid
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.agent.GroupWork
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.groupMedia
import com.henry.dalapp.agent.groupProgress
import com.henry.dalapp.agent.releaseMedia
import com.henry.dalapp.agent.validExpression
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.copyTo
import com.henry.dalapp.host.hostedAttachmentExtension
import com.henry.dalapp.host.validGroupMedia
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.util.UUID

private const val GROUP = "group:"
private const val WORK = "group-work:"
private const val PENDING = "group-pending:"
private const val DRAFT = "group-draft:"
internal const val GROUP_DRAFT_FILE_PREFIX = "group-draft-"
internal fun isPublicGroupJournal(id: String) = id.startsWith(GROUP) && validGroupId(id.removePrefix(GROUP))
private fun validGroupId(id: String) = runCatching { UUID.fromString(id).toString() }.getOrNull() == id
private fun publicJournal(id: String) = GROUP + id.also { require(validGroupId(it)) }
private fun draftJournal(id: String) = DRAFT + id.also { require(validGroupId(it)) }

/** Local editor state, separate from public history and from transferable group backups. */
@Serializable
data class GroupDraft(
    val text: String = "",
    val mentions: List<String> = emptyList(),
    val everyone: Boolean = false,
    val replyTo: String? = null,
    val attachments: List<MessageAttachment> = emptyList(),
)
private fun workPrefix(id: String) = "$WORK${id.also { require(validGroupId(it)) }}:"
private fun workJournal(id: String, memberId: String) = workPrefix(id) + memberId

@Serializable
data class GroupBackupItem(
    val id: String,
    val events: List<GroupEvent>,
    val work: Map<String, List<GroupWorkRecord>> = emptyMap(),
) {
    internal fun attachments(): Sequence<MessageAttachment> = events.asSequence().flatMap { it.attachments } +
        work.values.asSequence().flatten().flatMap { it.message.attachments }

    internal fun mapAttachments(transform: (MessageAttachment) -> MessageAttachment): GroupBackupItem = copy(
        events = events.map { it.copy(attachments = it.attachments.map(transform)) },
        work = work.mapValues { (_, rows) -> rows.map { it.copy(message = it.message.copy(
            attachments = it.message.attachments.map(transform), isStreaming = false,
        )) } },
    )
}

@Serializable
data class GroupWorkRecord(val after: String, val message: AgentMessage)

/** Remote admission or a local media receipt awaiting publication. Never replay a model call. */
@Serializable
data class PendingGroupRun(
    val groupId: String,
    val memberId: String,
    val runId: String,
    val triggerId: String,
    val stopping: Boolean = false,
    val compacting: Boolean = false,
)

private fun PendingGroupRun.requirePublication(event: GroupEvent) {
    require(!compacting && event.id == runId && event.sender?.id == memberId && event.triggerId == triggerId)
    if (stopping) require(event.text.isEmpty() && event.mentions.isEmpty() && event.replyTo == triggerId &&
        event.expression == null && event.attachments.isNotEmpty() && event.attachmentNames.isEmpty())
}

internal fun GroupBackupItem.valid(): Boolean {
    if (!validGroupId(id) || events.isEmpty()) return false
    val anchors = mutableMapOf<String, MutableSet<String>>()
    for ((member, rows) in work) {
        if (rows.isEmpty()) return false
        val ids = hashSetOf<Pair<String, String>>()
        for (row in rows) {
            if (row.message.id.isBlank() || row.message.isStreaming || !row.message.validExpression() ||
                !ids.add(row.after to row.message.id)) return false
            anchors.getOrPut(row.after) { hashSetOf() }.add(member)
        }
    }
    val history = GroupHistory()
    for (event in events) {
        if (!history.append(event) || !history.members.containsAll(anchors.remove(event.id).orEmpty())) return false
    }
    return anchors.isEmpty()
}

/** Phone-owned public history and separate per-member work streams. These hidden rows do not
 * participate in ordinary assistant/task flows, but use the common attachment columns and FK. */
class GroupStore internal constructor(
    private val db: DalappDatabase,
    private val writes: Mutex,
    private val attachments: AttachmentStore,
    private val cleanup: AttachmentCleanup,
) {
    private val dao = db.conversationDao()

    val threads: Flow<List<GroupThread>> = flow {
        val heads = dao.observeJournalHeads(GROUP)
        var previous = emptyMap<GroupJournalHead, GroupThread>()
        heads.distinctUntilChanged().collect {
            previous = writes.withLock {
                // The notification may predate a write queued ahead of this reader. Pair the
                // current physical row IDs and decoded histories under the same lock.
                heads.first().associateWith { head ->
                    previous[head] ?: GroupThread(head.id.removePrefix(GROUP), readEvents(head.id))
                }
            }
            emit(previous.values.toList())
        }
    }.distinctUntilChanged()

    /** Read the committed roster under the same lock as edits, not a potentially stale UI flow. */
    suspend fun authorizedGroups(memberId: String): List<GroupThread> = writes.withLock {
        dao.journalIds(GROUP).mapNotNull { journal ->
            val thread = GroupThread(journal.removePrefix(GROUP), readEvents(journal))
            thread.takeIf { it.profile.members.any { member -> member.id == memberId } }
        }
    }

    suspend fun create(profile: GroupProfile): String = writes.withLock {
        require(profile.isValid())
        val id = UUID.randomUUID().toString()
        val event = GroupEvent(id = UUID.randomUUID().toString(), profile = profile, createdAt = System.currentTimeMillis())
        val journal = publicJournal(id)
        db.withTransaction {
            check(dao.findById(journal) == null)
            dao.startConversation(ConversationEntity(id = journal, title = "", createdAt = event.createdAt),
                listOf(event.row(journal, 0)))
        }
        id
    }

    // Publication removes the pending row atomically. A pending run cannot own a published file.
    internal suspend fun discardInterruptedDownloadsLocked() {
        val pending = readPending().filter { HostedId.parse(it.memberId) != null }.mapTo(hashSetOf()) { it.runId }
        if (pending.isEmpty()) return
        val files = try {
            attachments.root.listFiles()
        } catch (_: SecurityException) {
            null
        }
        if (files == null) {
            Logger.getLogger(GroupStore::class.java.name).warning("Could not list interrupted group downloads")
            return
        }
        for (file in files) {
            if (!file.name.startsWith("group-") || file.name.removePrefix("group-").substringBefore('_') !in pending) continue
            try {
                Files.deleteIfExists(file.toPath())
            } catch (e: IOException) {
                Logger.getLogger(GroupStore::class.java.name).warning("Could not discard interrupted group download (${e.javaClass.simpleName})")
            } catch (e: SecurityException) {
                Logger.getLogger(GroupStore::class.java.name).warning("Could not discard interrupted group download (${e.javaClass.simpleName})")
            }
        }
    }

    /** Only publish after every attachment is complete. A lost connection keeps the run recoverable. */
    suspend fun publishHosted(run: PendingGroupRun, event: GroupEvent, fetch: suspend (HostFileRequest) -> HostFileChunk) =
        withContext(Dispatchers.IO) {
            run.requirePublication(event)
            require(HostedId.parse(run.memberId) != null && validGroupId(run.runId) && event.attachments.validGroupMedia())
            if (event.attachments.isNotEmpty()) writes.withLock { check(run in readPending()) }
            val staged = mutableListOf<File>()
            try {
                val files = event.attachments.map { descriptor ->
                    currentCoroutineContext().ensureActive()
                    val suffix = checkNotNull(descriptor.hostedAttachmentExtension())
                    val file = File.createTempFile("group-${run.runId}_", ".$suffix", attachments.root)
                    staged.add(file)
                    val request = HostFileRequest(attachmentId = descriptor.id, groupRunId = run.runId)
                    file.outputStream().use { request.copyTo(it, descriptor.sizeBytes, fetch) }
                    descriptor.copy(localPath = file.absolutePath)
                }
                writes.withLock {
                    val publication = currentCoroutineContext()
                    publication.ensureActive()
                    withContext(NonCancellable) {
                        db.withTransaction {
                            check(run in readPending())
                            appendLocked(run.groupId, event.copy(attachments = files))
                            dao.deleteMessages(PENDING, listOf(PENDING + run.runId))
                            publication.ensureActive()
                        }
                        staged.clear()
                    }
                }
            } finally {
                for (file in staged) java.nio.file.Files.deleteIfExists(file.toPath())
            }
        }

    /** The group draft journal is not a chat message; only its editor fields reach the inbox. */
    internal fun observeInboxDrafts(): Flow<Map<String, InboxDraft>> =
        db.localChatDao().observeGroupInboxDrafts(GROUP, DRAFT).distinctUntilChanged().map { rows ->
            buildMap {
                for (row in rows) {
                    val draft = AgentJson.decodeFromString<GroupDraft>(row.content)
                    InboxDraft(draft.text, row.hasAttachments, draft.everyone || draft.mentions.isNotEmpty())
                        .nonEmpty()?.let { put(row.chatId, it) }
                }
            }
        }

    suspend fun loadDraft(id: String): GroupDraft = writes.withLock {
        check(ownsJournal(publicJournal(id))) { "Group no longer exists" }
        readDraftLocked(draftJournal(id))
    }

    suspend fun saveDraft(id: String, draft: GroupDraft, requestId: String? = null): Unit = writes.withLock {
        val owner = publicJournal(id)
        check(ownsJournal(owner)) { "Group no longer exists" }
        val journal = draftJournal(id)
        val previous = readDraftLocked(journal)
        val next = draft.copy(attachments = normalize(draft.attachments))
        if (previous == next && requestId == null) return@withLock
        withContext(NonCancellable) {
            db.withTransaction {
                if (requestId != null) db.localChatDao().recordReceipt(owner, requestId)
                if (next == GroupDraft()) dao.deleteById(journal)
                else {
                    if (dao.findById(journal) == null) dao.upsert(ConversationEntity(id = journal, title = ""))
                    dao.upsertMessage(row(journal, 0, System.currentTimeMillis(), next.attachments,
                        AgentJson.encodeToString(next.copy(attachments = emptyList()))).copy(id = journal))
                }
                cleanup.enqueue((previous.attachments - next.attachments.toSet()).map { it.localPath })
            }
            cleanup.drainAfterCommit()
        }
    }

    /** A committed user message takes ownership of every draft attachment in the same transaction. */
    suspend fun sendDraft(id: String, expected: GroupDraft, event: GroupEvent): Unit = writes.withLock {
        val journal = draftJournal(id)
        check(readDraftLocked(journal) == expected.copy(attachments = normalize(expected.attachments))) {
            "Group draft changed before send"
        }
        require(event.sender == null && event.profile == null && event.text == expected.text.trim() &&
            event.attachments == expected.attachments)
        if (event.remoteAttachmentRecipients.isNotEmpty()) require(com.henry.dalapp.host.HostUpload.accepts(event.attachments))
        db.withTransaction {
            appendLocked(id, event)
            dao.deleteById(journal)
        }
    }

    private suspend fun readDraftLocked(journal: String): GroupDraft {
        if (dao.findById(journal) == null) return GroupDraft()
        check(ownsJournal(journal)) { "Group draft journal conflicts with an existing conversation" }
        val row = dao.getMessages(journal).single()
        return AgentJson.decodeFromString<GroupDraft>(row.content).copy(attachments = AgentJson.decodeFromString(row.attachmentsJson))
    }

    suspend fun append(id: String, event: GroupEvent): Unit = writes.withLock { appendLocked(id, event) }

    private suspend fun appendLocked(id: String, event: GroupEvent, history: List<GroupEvent>? = null) {
        val journal = publicJournal(id)
        val prefix = history ?: requireEvents(journal)
        val committed = event.copy(attachments = normalize(event.attachments))
        prefix.firstOrNull { it.id == event.id }?.let { prior ->
            // Reconnection replays progress from the start. Keep the name and device recorded
            // at publication, even if a later roster update renamed the same member.
            val replay = if (prior.progress && prior.sender?.id == committed.sender?.id) {
                committed.copy(sender = prior.sender)
            } else committed
            require(prior == replay) { "Group event ID already used" }
            return
        }
        val ledger = GroupHistory()
        check(prefix.all(ledger::append)) { "Invalid stored group history" }
        require(ledger.append(committed)) { "Invalid group event" }
        dao.appendToHistory(journal, committed.row(journal, 0))
    }

    class SyncSnapshot internal constructor(internal val head: GroupJournalHead, val thread: GroupThread) {
        val memberIds: Set<String> = thread.profile.members.mapTo(hashSetOf()) { it.id }
    }

    suspend fun readSyncSnapshot(id: String, previous: SyncSnapshot?): SyncSnapshot? = writes.withLock {
        val journal = publicJournal(id)
        if (!ownsJournal(journal)) return@withLock null
        val head = GroupJournalHead(journal, checkNotNull(dao.historyTailId(journal)))
        previous?.takeIf { it.head == head } ?: SyncSnapshot(head, GroupThread(id, readEvents(journal)))
    }

    suspend fun get(id: String): GroupThread? = writes.withLock {
        if (!validGroupId(id)) return@withLock null
        val journal = publicJournal(id)
        if (!ownsJournal(journal)) null else GroupThread(id, readEvents(journal))
    }

    suspend fun work(id: String, memberId: String): List<GroupWork> = writes.withLock { workLocked(id, memberId) }

    private suspend fun workLocked(id: String, memberId: String) =
        readWork(workJournal(id, memberId)).groupBy({ it.after }, { it.message }).map { (after, records) ->
            GroupWork(after, records)
        }

    /** Called by the repository under the shared write lock, after provider revalidation. */
    internal suspend fun appendSummaryLocked(group: GroupTurn, summary: DalappRepository.PendingSummary) {
        val id = group.input.thread.id
        val owner = group.input.memberId
        val history = requireEvents(publicJournal(id))
        if (history != group.input.thread.events || group.history(workLocked(id, owner)).map { it.id } != summary.sourceIds) {
            throw DalappRepository.HistoryChanged()
        }
        val journal = workJournal(id, owner)
        if (dao.findById(journal) == null) dao.upsert(ConversationEntity(id = journal, title = ""))
        dao.appendToHistory(journal, GroupWorkRecord(history.last().id, summary.message).row(journal, 0))
    }

    /** Start the member's private turn without recognizing synthetic calls as public progress. */
    suspend fun recordQuestion(group: GroupTurn, question: AgentMessage, prelude: List<AgentMessage>): Unit = writes.withLock {
        val input = group.input
        val id = input.thread.id
        val after = input.thread.events.last().id
        require(HostedId.parse(input.memberId) == null && question == group.question.copy(conversationNotice = question.conversationNotice))
        requireWorkAnchor(requireEvents(publicJournal(id)), input.memberId, after)
        require(prelude.isEmpty() || DeliverResponseProtocol.matchPreludeAt(prelude, 0)?.messages == prelude)
        require(prelude.all { !it.isStreaming && !it.isError && !it.privateToTurn && it.attachments.isEmpty() && it.validExpression() })
        val journal = workJournal(id, input.memberId)
        val committed = (listOf(question.copy(attachments = normalize(question.attachments))) + prelude).map { GroupWorkRecord(after, it) }
        val ids = committed.mapTo(hashSetOf()) { it.message.id }
        require(ids.size == committed.size && ids.none { it.isBlank() })
        val previous = readWork(journal)
        val start = previous.indexOfFirst { it.after == after && it.message.id == question.id }
        if (start >= 0) {
            require(previous.drop(start).take(committed.size) == committed) { "Group question batch already used" }
            return@withLock
        }
        require(previous.none { it.after == after && it.message.id in ids }) { "Group work record ID already used" }
        db.withTransaction {
            if (dao.findById(journal) == null) dao.upsert(ConversationEntity(id = journal, title = ""))
            for (record in committed) dao.appendToHistory(journal, record.row(journal, 0))
        }
    }

    private fun requireWorkAnchor(history: List<GroupEvent>, memberId: String, after: String) {
        val anchor = history.indexOfFirst { it.id == after }
        require(anchor >= 0)
        require(history.subList(0, anchor + 1).asReversed().firstNotNullOfOrNull { it.profile }?.members?.any { it.id == memberId } == true)
    }

    suspend fun record(
        id: String, memberId: String, after: String, message: AgentMessage,
        localRun: PendingGroupRun? = null, reviewedMedia: Set<String> = emptySet(), allowProgress: () -> Boolean = { true },
    ): com.henry.dalapp.agent.GroupProgress? = writes.withLock {
        val history = requireEvents(publicJournal(id))
        requireWorkAnchor(history, memberId, after)
        require(message.id.isNotBlank())
        require(!message.isStreaming && !message.privateToTurn && message.validExpression())
        if (localRun != null) require(localRun.groupId == id && localRun.memberId == memberId && HostedId.parse(memberId) == null)
        val journal = workJournal(id, memberId)
        val committed = GroupWorkRecord(after, message.copy(attachments = normalize(message.attachments)))
        val previous = readWork(journal)
        previous.firstOrNull { it.after == after && it.message.id == message.id }?.let { prior ->
            require(prior == committed) { "Group work record ID already used" }
            return@withLock null
        }
        val mediaTurn = localRun?.takeIf {
            reviewedMedia.isNotEmpty() || message.expression != null || message.groupMedia().isNotEmpty() ||
                com.henry.dalapp.agent.TaskPlanTool.fromReceipt(message) != null
        }?.let { GroupTurn(GroupInput(GroupThread(id, history), memberId, it.triggerId)) }
        db.withTransaction {
            if (dao.findById(journal) == null) dao.upsert(ConversationEntity(id = journal, title = ""))
            if (reviewedMedia.isNotEmpty()) {
                val rows = dao.getMessages(journal)
                check(rows.size == previous.size)
                val start = previous.indexOfLast { it.after == after && it.message.role == MessageRole.USER }
                check(previous.getOrNull(start)?.message?.id == checkNotNull(mediaTurn).question.id)
                val matched = previous.withIndex().filter { (index, record) ->
                    index > start && record.after == after && record.message.id in reviewedMedia
                }
                check(matched.size == reviewedMedia.size)
                for ((index, record) in matched) {
                    val files = record.message.releaseMedia(message).attachments
                    dao.upsertMessage(rows[index].copy(attachmentsJson = AgentJson.encodeToString(files)))
                }
            }
            dao.appendToHistory(journal, committed.row(journal, 0))
            if (localRun != null && mediaTurn != null) {
                // Reopening or handing back a plan can also withdraw earlier products. Re-read the
                // committed set, including receipts released above, rather than inferring it from one row.
                if (mediaTurn.recoverMedia(workLocked(id, memberId)) != null) trackLocked(localRun)
                else if (localRun in readPending()) dao.deleteMessages(PENDING, listOf(PENDING + localRun.runId))
            }
            val progress = if (localRun != null && allowProgress()) message.groupProgress() else null
            if (localRun != null && progress?.text != null) {
                val sender = history.asReversed().firstNotNullOf { it.profile }.members.single { it.id == memberId }
                appendLocked(id, progress.event(sender, localRun.triggerId), history = history)
            }
            progress
        }
    }

    suspend fun publishLocal(run: PendingGroupRun, event: GroupEvent) = writes.withLock {
        run.requirePublication(event)
        require(HostedId.parse(run.memberId) == null)
        val history = requireEvents(publicJournal(run.groupId))
        val pending = readPending().singleOrNull { it.runId == run.runId }
        check(if (event.attachments.isEmpty()) pending == null else pending == run)
        if (event.attachments.isNotEmpty()) {
            val turn = GroupTurn(GroupInput(GroupThread(run.groupId, history), run.memberId, run.triggerId))
            val committed = turn.recoverMedia(workLocked(run.groupId, run.memberId))?.attachments
            require(normalize(event.attachments) == committed)
            for (file in event.attachments) if (file.isGroupFileSnapshot()) checkNotNull(attachments.ownedGroupFile(file))
        }
        val publication = currentCoroutineContext()
        db.withTransaction {
            appendLocked(run.groupId, event, history)
            dao.deleteMessages(PENDING, listOf(PENDING + run.runId))
            publication.ensureActive()
        }
    }

    suspend fun clear(id: String, expectedTail: String): Unit = writes.withLock {
        check(readPending().none { it.groupId == id })
        val journal = publicJournal(id)
        val history = requireEvents(journal)
        check(history.last().id == expectedTail)
        val first = GroupEvent(profile = GroupThread(id, history).profile)
        withContext(NonCancellable) {
            db.withTransaction {
                val released = removeLocked(id)
                dao.startConversation(ConversationEntity(id = journal, title = "", createdAt = first.createdAt),
                    listOf(first.row(journal, 0)))
                rebaseDraftReplyLocked(id) { false }
                cleanup.enqueue(released.map { it.localPath })
            }
            cleanup.drainAfterCommit()
        }
    }

    suspend fun delete(id: String): Unit = writes.withLock {
        check(readPending().none { it.groupId == id }) { "Group has an unconfirmed remote run" }
        withContext(NonCancellable) {
            db.withTransaction { cleanup.enqueue(removeLocked(id, deleteDraft = true).map { it.localPath }) }
            cleanup.drainAfterCommit()
        }
    }

    suspend fun pending(): List<PendingGroupRun> = writes.withLock { readPending() }

    /** Fence stale automatic replies on both hosts. Only remote runs need a stop RPC. */
    suspend fun stopPending(groupId: String): List<PendingGroupRun> = writes.withLock {
        val runs = readPending().filter { it.groupId == groupId }
        if (runs.any { !it.stopping }) db.withTransaction {
            val rows = dao.getMessages(PENDING).associateBy { it.id }
            for (run in runs) if (!run.stopping) {
                val stored = rows.getValue(PENDING + run.runId)
                dao.upsertMessage(stored.copy(content = AgentJson.encodeToString(run.copy(stopping = true))))
            }
        }
        runs.filter { HostedId.parse(it.memberId) != null }.map { it.copy(stopping = true) }
    }

    suspend fun track(run: PendingGroupRun): Unit = writes.withLock { trackLocked(run) }

    private suspend fun trackLocked(run: PendingGroupRun) {
        require(run.runId.isNotBlank() && !run.stopping)
        val pending = readPending()
        val prior = pending.firstOrNull { it.runId == run.runId }
        if (prior == run) return
        require(prior == null) { "Remote run ID already used" }
        check(pending.none { it.groupId == run.groupId && it.memberId == run.memberId }) {
            "Member already has an unconfirmed run in this group"
        }
        val history = requireEvents(publicJournal(run.groupId))
        if (run.compacting) require(HostedId.parse(run.memberId) != null && run.triggerId == history.last().id)
        else require(run.memberId in history.firstOrNull { it.id == run.triggerId }?.mentions.orEmpty())
        require(history.asReversed().firstNotNullOfOrNull { it.profile }?.members?.any { it.id == run.memberId } == true)
        db.withTransaction {
            if (dao.findById(PENDING) == null) dao.upsert(ConversationEntity(id = PENDING, title = ""))
            val record = row(PENDING, 0, System.currentTimeMillis(), emptyList(), AgentJson.encodeToString(run))
                .copy(id = PENDING + run.runId)
            dao.appendToHistory(PENDING, record)
        }
    }

    suspend fun forget(runId: String): Unit = writes.withLock {
        if (readPending().any { it.runId == runId }) dao.deleteMessages(PENDING, listOf(PENDING + runId))
    }

    private suspend fun readPending(): List<PendingGroupRun> {
        if (dao.findById(PENDING) == null) return emptyList()
        check(ownsJournal(PENDING)) { "Remote run journal conflicts with an existing conversation" }
        return dao.getMessages(PENDING).map { AgentJson.decodeFromString<PendingGroupRun>(it.content) }
    }

    /** Caller holds the repository lock. */
    internal suspend fun snapshotLocked(): List<GroupBackupItem> = dao.journalIds(GROUP).map { journal ->
        val id = journal.removePrefix(GROUP)
        val prefix = workPrefix(id)
        GroupBackupItem(id, readEvents(journal), dao.journalIds(prefix).associate { it.removePrefix(prefix) to readWork(it) })
    }

    /** Caller holds the repository lock; check before staging any files for restore. */
    internal suspend fun validateRestoreLocked(items: List<GroupBackupItem>) {
        if (items.isEmpty()) return
        val pendingGroups = readPending().mapTo(hashSetOf()) { it.groupId }
        if (items.any { it.id in pendingGroups }) {
            throw BackupRestoreBusyException("该群还有待核对的回复，暂时无法恢复。")
        }
        for (item in items) {
            for (journal in listOf(publicJournal(item.id)) + item.work.keys.map { workJournal(item.id, it) }) {
                if (dao.findById(journal) != null && !ownsJournal(journal)) {
                    throw BackupFormatException("备份中的群聊编号与本机记录冲突")
                }
            }
        }
    }

    /** Caller holds the repository lock and the restore transaction. */
    internal suspend fun restoreLocked(items: List<GroupBackupItem>): List<MessageAttachment> = buildList {
        for (item in items) {
            addAll(removeLocked(item.id))
            val journal = publicJournal(item.id)
            dao.startConversation(ConversationEntity(id = journal, title = "", createdAt = item.events.first().createdAt,
                updatedAt = item.events.last().createdAt), item.events.mapIndexed { index, event -> event.row(journal, index) })
            rebaseDraftReplyLocked(item.id) { reply -> item.events.any { it.id == reply } }
            for ((member, work) in item.work) {
                val log = workJournal(item.id, member)
                dao.startConversation(ConversationEntity(id = log, title = ""), work.mapIndexed { index, row -> row.row(log, index) })
            }
        }
    }

    /** Preserve editor data across history replacement, but never point it at a missing event. */
    private suspend fun rebaseDraftReplyLocked(id: String, contains: (String) -> Boolean) {
        val journal = draftJournal(id)
        val draft = readDraftLocked(journal)
        val reply = draft.replyTo ?: return
        if (contains(reply)) return
        val next = draft.copy(replyTo = null)
        if (next == GroupDraft()) dao.deleteById(journal)
        else {
            val row = dao.getMessages(journal).single()
            dao.upsertMessage(row.copy(content = AgentJson.encodeToString(next.copy(attachments = emptyList()))))
        }
    }

    private suspend fun removeLocked(id: String, deleteDraft: Boolean = false): List<MessageAttachment> = buildList {
        val public = publicJournal(id)
        if (!ownsJournal(public)) return@buildList
        if (deleteDraft) {
            val draft = draftJournal(id)
            addAll(readDraftLocked(draft).attachments)
            dao.deleteById(draft)
        }
        db.requestLogDao().deleteGroupRequests(workPrefix(id))
        for (journal in dao.journalIds(workPrefix(id)) + public) {
            for (row in dao.getMessages(journal)) addAll(AgentJson.decodeFromString<List<MessageAttachment>>(row.attachmentsJson))
            // Timeline replacement retains the owner row and its local import receipts.
            if (journal == public && !deleteDraft) dao.clearMessages(journal) else dao.deleteById(journal)
        }
    }

    private suspend fun ownsJournal(id: String): Boolean {
        val row = dao.findById(id) ?: return false
        return row.journalHomeKey == null && db.assistantDao().find(id) == null
    }

    private suspend fun requireEvents(journal: String): List<GroupEvent> {
        check(ownsJournal(journal)) { "Group no longer exists" }
        return readEvents(journal).also { check(it.isNotEmpty()) }
    }

    private suspend fun readEvents(journal: String) = dao.getMessages(journal).map { row ->
        AgentJson.decodeFromString<GroupEvent>(row.content).copy(attachments = AgentJson.decodeFromString(row.attachmentsJson))
    }

    private suspend fun readWork(journal: String): List<GroupWorkRecord> {
        if (dao.findById(journal) == null) return emptyList()
        check(ownsJournal(journal)) { "Group work journal conflicts with an existing conversation" }
        return dao.getMessages(journal).map { row ->
            val record = AgentJson.decodeFromString<GroupWorkRecord>(row.content)
            val message = record.message.copy(attachments = AgentJson.decodeFromString(row.attachmentsJson))
            check(message.validExpression()) { "Invalid stored group reply layout" }
            record.copy(message = message)
        }
    }

    private fun normalize(files: List<MessageAttachment>): List<MessageAttachment> = files.map { attachment ->
        if (attachment.localPath.isEmpty()) attachment else attachment.copy(localPath = requireNotNull(
            attachments.resolveOwned(attachment.localPath),
        ) { "Group attachment is not owned by Dalapp" }.path)
    }

    private fun GroupEvent.row(journal: String, index: Int) = row(journal, index, createdAt, attachments,
        AgentJson.encodeToString(copy(attachments = emptyList())))

    private fun GroupWorkRecord.row(journal: String, index: Int) = row(journal, index, message.createdAt, message.attachments,
        AgentJson.encodeToString(copy(message = message.copy(attachments = emptyList(), isStreaming = false))))

    private fun row(journal: String, index: Int, at: Long, files: List<MessageAttachment>, body: String) = MessageEntity(
        id = UUID.randomUUID().toString(), conversationId = journal, position = index, role = MessageRole.NOTICE.name,
        content = body, createdAt = at, attachmentsJson = AgentJson.encodeToString(files),
    )
}
