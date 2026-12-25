package com.henry.dalapp.tasks

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import androidx.room.withTransaction
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.storage.ConversationEntity
import com.henry.dalapp.storage.DalappDatabase
import com.henry.dalapp.storage.SshEnvironmentDao
import com.henry.dalapp.storage.toDomain
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import java.time.DateTimeException
import java.util.UUID

@Entity(
    tableName = "scheduled_tasks",
    foreignKeys = [ForeignKey(
        entity = ConversationEntity::class, parentColumns = ["id"], childColumns = ["conversationId"],
        onDelete = ForeignKey.SET_NULL,
    )],
    indices = [Index(value = ["conversationId"], unique = true)],
)
internal data class TaskRow(
    @PrimaryKey val id: String,
    val revision: String,
    val specJson: String,
    val nextAt: Long?,
    val manualAt: Long?,
    val baseline: String?,
    val conversationId: String?,
) {
    fun task() = ScheduledTask(id, revision, AgentJson.decodeFromString<TaskSpec>(specJson), nextAt, manualAt, baseline, conversationId)
}

@Entity(
    tableName = "task_runs",
    foreignKeys = [
        ForeignKey(entity = TaskRow::class, parentColumns = ["id"], childColumns = ["taskId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = ConversationEntity::class, parentColumns = ["id"], childColumns = ["conversationId"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index(value = ["taskId", "status"]), Index("conversationId"), Index(value = ["startedAt", "id"])],
)
internal data class TaskRunRow(
    @PrimaryKey val id: String,
    val taskId: String,
    val title: String,
    val startedAt: Long,
    val status: RunStatus,
    val conversationId: String? = null,
    val detail: String = "",
    val finishedAt: Long? = null,
    val cursor: String? = null,
    val pendingNotice: TaskKind? = null,
    val kind: TaskKind? = null,
    val claimedAssistantId: String? = null,
) {
    fun run() = TaskRun(id, taskId, title, startedAt, status, conversationId, detail, finishedAt, cursor)
}

@Dao
internal interface TaskDao {
    @Query("SELECT * FROM scheduled_tasks ORDER BY COALESCE(manualAt, nextAt) IS NULL, COALESCE(manualAt, nextAt), id")
    fun observeTasks(): Flow<List<TaskRow>>

    // Ended rows are bounded on writes, so this includes every active run without a separate query.
    @Query("SELECT * FROM task_runs ORDER BY startedAt DESC, id DESC")
    fun observeRuns(): Flow<List<TaskRunRow>>

    @Query("""
        SELECT r.id AS runId, r.taskId, r.title, r.status, r.kind, r.detail, r.finishedAt,
               r.conversationId AS journalId, owner.conversationId AS assistantId,
               COALESCE(r.claimedAssistantId, journalOwner.conversationId) AS originatingAssistantId
        FROM task_runs r
        LEFT JOIN conversations journal ON journal.id = r.conversationId
        LEFT JOIN local_assistants journalOwner ON journalOwner.memoryKey = journal.journalHomeKey
        LEFT JOIN local_assistants owner ON owner.conversationId = COALESCE(r.claimedAssistantId, journalOwner.conversationId)
        WHERE r.finishedAt IS NOT NULL
        ORDER BY r.finishedAt DESC, r.id DESC LIMIT :limit
    """)
    fun observeInboxReceipts(limit: Int): Flow<List<InboxTaskReceipt>>

    @Query("SELECT * FROM scheduled_tasks")
    suspend fun allTasks(): List<TaskRow>

    @Query("SELECT * FROM scheduled_tasks WHERE id = :id")
    suspend fun getTask(id: String): TaskRow?

    @Query("SELECT * FROM task_runs WHERE id = :id")
    suspend fun getRun(id: String): TaskRunRow?

    @Query("SELECT EXISTS(SELECT 1 FROM task_runs WHERE conversationId = :id) OR EXISTS(SELECT 1 FROM scheduled_tasks WHERE conversationId = :id)")
    suspend fun hasJournal(id: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM task_runs WHERE conversationId = :id AND status IN (:active))")
    suspend fun hasActiveJournal(id: String, active: List<RunStatus> = RunStatus.entries.filter(RunStatus::active)): Boolean

    @Query("SELECT DISTINCT conversationId FROM task_runs WHERE taskId = :taskId AND conversationId IS NOT NULL")
    suspend fun runJournals(taskId: String): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM task_runs WHERE taskId = :taskId AND status IN (:active))")
    suspend fun isActive(taskId: String, active: List<RunStatus>): Boolean

    @Insert suspend fun insert(row: TaskRow)
    @Update suspend fun update(row: TaskRow)
    @Insert suspend fun insert(row: TaskRunRow)
    @Update suspend fun update(row: TaskRunRow)

    @Query("DELETE FROM scheduled_tasks WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE scheduled_tasks SET conversationId = :conversationId WHERE id = :taskId")
    suspend fun linkTask(taskId: String, conversationId: String)

    @Query("UPDATE task_runs SET conversationId = :conversationId WHERE id = :runId")
    suspend fun linkRun(runId: String, conversationId: String)

    @Query("SELECT * FROM task_runs WHERE pendingNotice IS NOT NULL ORDER BY startedAt, id")
    suspend fun pendingNotices(): List<TaskRunRow>

    @Query("UPDATE task_runs SET pendingNotice = NULL WHERE id = :id")
    suspend fun noticeHandled(id: String)

    @Query("SELECT * FROM task_runs WHERE status IN (:statuses)")
    suspend fun runsWithStatus(statuses: List<RunStatus>): List<TaskRunRow>

    @Query("SELECT EXISTS(SELECT 1 FROM task_runs WHERE conversationId = :id)")
    suspend fun hasRunJournal(id: String): Boolean

    @Query("""
        WITH old_runs AS (
            SELECT id, conversationId FROM task_runs WHERE status NOT IN (:active) AND pendingNotice IS NULL
              AND NOT EXISTS (SELECT 1 FROM chat_inflight WHERE owner = task_runs.conversationId)
            ORDER BY COALESCE(finishedAt, startedAt) DESC, id DESC LIMIT -1 OFFSET :keep
        )
        SELECT DISTINCT old.conversationId FROM old_runs old
        WHERE old.conversationId IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM scheduled_tasks t WHERE t.conversationId = old.conversationId)
          AND NOT EXISTS (SELECT 1 FROM task_runs r WHERE r.conversationId = old.conversationId
                          AND r.id NOT IN (SELECT id FROM old_runs))
    """)
    suspend fun orphanedByTrim(active: List<RunStatus>, keep: Int): List<String>

    @Query("""
        DELETE FROM task_runs WHERE id IN (
            SELECT id FROM task_runs WHERE status NOT IN (:active) AND pendingNotice IS NULL
              AND NOT EXISTS (SELECT 1 FROM chat_inflight WHERE owner = task_runs.conversationId)
            ORDER BY COALESCE(finishedAt, startedAt) DESC, id DESC LIMIT -1 OFFSET :keep
        )
    """)
    suspend fun trim(active: List<RunStatus>, keep: Int)
}

/** The plan and its consumed occurrence are persisted before the caller can start a task. */
class TaskStore internal constructor(
    private val db: DalappDatabase,
    private val sshDevices: SshEnvironmentDao,
    private val writeMutex: Mutex,
    private val outputs: TaskOutputs,
    // The repo drops database references inside our transaction and returns post-commit file cleanup.
    private val removeJournals: suspend (List<String>) -> (suspend () -> Unit),
) {
    private val dao = db.taskDao()
    private var recovered = false

    val tasks: Flow<List<ScheduledTask>> = dao.observeTasks().map { rows -> rows.map { it.task() } }
    val runs: Flow<List<TaskRun>> = dao.observeRuns().map { rows -> rows.map { it.run() } }

    /** Global phone task inbox, including tasks with no assistant. */
    fun observeInboxTaskReceipts(): Flow<List<InboxTaskReceipt>> =
        dao.observeInboxReceipts(RECENT_RUNS).distinctUntilChanged()

    suspend fun get(id: String): ScheduledTask? = dao.getTask(id)?.task()

    suspend fun save(original: ScheduledTask?, spec: TaskSpec, now: Long, register: suspend (ScheduledTask) -> Unit = {}) =
        replace(original, register) { current ->
            spec.validate()
            TaskRow(
                id = current?.id ?: newId(), revision = newId(), specJson = AgentJson.encodeToString(spec),
                nextAt = nextFor(spec, now), manualAt = null, baseline = current?.takeIf { it.task().spec.sameBaselineInput(spec) }?.baseline,
                conversationId = current?.takeIf { it.task().spec.assistantId == spec.assistantId }?.conversationId,
            )
        }

    suspend fun setEnabled(original: ScheduledTask, enabled: Boolean, now: Long, register: suspend (ScheduledTask) -> Unit = {}) =
        replace(original, register) { row ->
            requireTime(now)
            val current = checkNotNull(row)
            check(if (enabled) current.nextAt == null else current.nextAt != null || current.manualAt != null) {
                "Task is already in that state"
            }
            current.copy(revision = newId(), nextAt = if (enabled) nextFor(current.task().spec, now) else null, manualAt = null)
        }

    suspend fun runNow(original: ScheduledTask, now: Long, register: suspend (ScheduledTask) -> Unit = {}) =
        replace(original, register) { row ->
            requireTime(now)
            val current = checkNotNull(row)
            check(current.manualAt == null) { "Task already has a manual occurrence" }
            current.copy(revision = newId(), manualAt = now)
        }

    private suspend fun ownerMode(id: String): ApprovalMode? {
        val owner = db.assistantDao().conversation(id)?.takeIf { it.isAssistant } ?: return null
        return ApprovalMode.valueOf(owner.conversation.approvalMode)
    }

    /** Called in the owner's settings transaction. A parked occurrence has no right to resume under new permissions. */
    internal suspend fun pauseForApprovalChange(id: String, mode: ApprovalMode) =
        pauseAssistantPlans(id, "好友权限已改变，请核对已完成的操作，再确认计划。", mode)

    private suspend fun pauseAssistantPlans(id: String, detail: String, mode: ApprovalMode?) {
        val plans = dao.allTasks().filter { it.task().spec.let { spec -> spec.usesModel && spec.assistantId == id } }
        if (plans.isEmpty()) return
        val ids = plans.mapTo(hashSetOf()) { it.id }
        for (run in dao.runsWithStatus(active)) if (run.taskId in ids) {
            check(run.status == RunStatus.CONTINUING) { "Assistant task still executing" }
            dao.update(run.ended(RunStatus.STOPPED, detail, System.currentTimeMillis(), false))
        }
        for (row in plans) {
            val spec = row.task().spec
            val restricted = if (mode == null) row.specJson else AgentJson.encodeToString(spec.copy(approval = spec.approval.forSchedule(mode)))
            dao.update(row.copy(revision = newId(), nextAt = null, manualAt = null, specJson = restricted))
        }
    }

    private suspend fun validateExecutionTarget(spec: TaskSpec) {
        if (!spec.usesModel) return
        val owner = spec.assistantId?.takeIf(String::isNotBlank) ?: throw TaskTargetUnavailable(TaskTargetIssue.ASSISTANT_MISSING)
        val mode = ownerMode(owner) ?: throw TaskTargetUnavailable(TaskTargetIssue.ASSISTANT_MISSING)
        if (spec.approval.forSchedule(mode) != spec.approval) throw TaskTargetUnavailable(TaskTargetIssue.APPROVAL_CHANGED)
        val id = spec.workspaceId ?: return
        val ssh = sshDevices.findById(id)?.toDomain()
            ?: throw TaskTargetUnavailable(TaskTargetIssue.DEVICE_MISSING)
        if (!ssh.allowsAssistant(owner)) throw TaskTargetUnavailable(TaskTargetIssue.DEVICE_NOT_AUTHORIZED)
    }

    // The worker passes through recover() on this same mutex before looking up its ticket.
    // Publish the revision only after registration; an orphaned ticket can never match a different revision.
    private suspend fun replace(original: ScheduledTask?, register: suspend (ScheduledTask) -> Unit,
                                prepare: (TaskRow?) -> TaskRow): ScheduledTask = writeMutex.withLock {
        val current = original?.let { editable(it) }
        val row = prepare(current)
        val saved = row.task()
        if (saved.dueAt != null) {
            validateExecutionTarget(saved.spec)
            register(saved)
        }
        val previousJournal = current?.conversationId?.takeIf { it != row.conversationId }
        if (previousJournal == null) {
            if (current == null) dao.insert(row) else dao.update(row)
        } else withContext(NonCancellable) {
            val cleanup = db.withTransaction {
                val cleanupFiles = if (dao.hasRunJournal(previousJournal)) null else removeJournals(listOf(previousJournal))
                dao.update(row)
                cleanupFiles
            }
            cleanup?.invoke()
        }
        saved
    }

    /** Called inside the owner's deletion transaction, already holding writeMutex. Invalidate
     * outstanding worker tickets but keep the user's plans, results and non-model reminders. */
    internal suspend fun retireAssistant(id: String) = pauseAssistantPlans(id, "原好友已删除，任务已停止。", null)

    suspend fun delete(original: ScheduledTask): Unit = writeMutex.withLock {
        withContext(NonCancellable) {
            val cleanup = db.withTransaction {
                val row = editable(original)
                val journals = (dao.runJournals(row.id) + listOfNotNull(row.conversationId)).distinct()
                val cleanupFiles = removeJournals(journals)
                dao.delete(row.id)
                cleanupFiles
            }
            sweepOutputs()
            cleanup()
        }
    }

    private suspend fun approvalCurrent(task: ScheduledTask): Boolean {
        if (!task.spec.usesModel) return true
        val owner = task.spec.assistantId ?: return false
        val mode = ownerMode(owner) ?: return false
        if (task.spec.approval.forSchedule(mode) == task.spec.approval) return true
        pauseForApprovalChange(owner, mode)
        return false
    }

    suspend fun claim(original: ScheduledTask, now: Long): TaskRun? = write {
        requireTime(now)
        val plan = dao.getTask(original.id) ?: return@write null
        val current = plan.task()
        val due = current.dueAt ?: return@write null
        if (current.revision != original.revision || due != original.dueAt || due > now || dao.isActive(current.id, active)) {
            return@write null
        }
        if (!approvalCurrent(current)) return@write null
        val next = current.nextAt?.let {
            if (it <= now) current.spec.timing.nextAfter(now)?.takeIf { next -> next <= LAST_SUPPORTED_MILLIS } else it
        }
        val run = TaskRunRow(
            newId(), current.id, current.spec.title, now, RunStatus.RUNNING,
            kind = current.spec.kind, claimedAssistantId = current.spec.assistantId.takeIf { current.spec.usesModel },
        )
        dao.update(plan.copy(nextAt = next, manualAt = null))
        dao.insert(run)
        run.run()
    }

    suspend fun run(id: String): TaskRun? = dao.getRun(id)?.run()

    suspend fun claimContinuation(task: ScheduledTask, runId: String, cursor: String): TaskRun? = write {
        val row = dao.getRun(runId) ?: return@write null
        val plan = dao.getTask(task.id)?.task() ?: return@write null
        if (row.taskId != task.id || row.status != RunStatus.CONTINUING || row.cursor != cursor ||
            plan.revision != task.revision || plan.spec != task.spec || !approvalCurrent(plan)) return@write null
        val claimed = row.copy(status = RunStatus.RUNNING)
        dao.update(claimed)
        claimed.run()
    }

    suspend fun approval(runId: String, waiting: Boolean): Unit = write {
        val row = dao.getRun(runId) ?: return@write
        val target = if (waiting) RunStatus.APPROVAL else RunStatus.RUNNING
        if (row.status.executing && row.status != target) dao.update(row.copy(status = target))
    }

    suspend fun pendingNotices(): List<Pair<TaskRun, TaskKind>> =
        dao.pendingNotices().map { it.run() to checkNotNull(it.pendingNotice) }

    suspend fun noticeHandled(id: String) = writeMutex.withLock { dao.noticeHandled(id) }

    private suspend fun TaskRunRow.ended(status: RunStatus, detail: String, now: Long, notificationsEnabled: Boolean): TaskRunRow {
        val spec = if (notificationsEnabled) dao.getTask(taskId)?.task()?.spec else null
        val pending = spec?.takeIf { TaskResult(status, detail).shouldNotify(it.notice) }?.kind
        return copy(status = status, detail = detail, finishedAt = maxOf(now, startedAt), cursor = null,
            pendingNotice = pending, kind = kind ?: pending)
    }

    /** Remove orphaned logs before trimming their last FK, and clean files only after commit. */
    private suspend fun trimHistory(): suspend () -> Unit {
        val cleanup = removeJournals(dao.orphanedByTrim(active, RECENT_RUNS))
        dao.trim(active, RECENT_RUNS)
        return cleanup
    }

    suspend fun finish(runId: String, status: RunStatus, detail: String, now: Long, baseline: String? = null,
                       notificationsEnabled: Boolean = false): Boolean = writeMutex.withLock {
        require(!status.active)
        requireTime(now)
        withContext(NonCancellable) {
            val cleanup = db.withTransaction {
                val row = dao.getRun(runId) ?: return@withTransaction null
                if (!row.status.executing && !(row.status == RunStatus.CONTINUING && status == RunStatus.STOPPED)) {
                    return@withTransaction null
                }
                dao.update(row.ended(status, detail, now, notificationsEnabled))
                if (baseline != null && (status == RunStatus.SUCCEEDED || status == RunStatus.QUIET)) {
                    val plan = checkNotNull(dao.getTask(row.taskId))
                    dao.update(plan.copy(baseline = baseline))
                }
                trimHistory()
            } ?: return@withContext false
            outputs.discard(runId)
            cleanup()
            true
        }
    }

    /** RUNNING may be writing a sidecar outside the lock. CONTINUING must retain it until
     * the next worker claims the run and verifies the archive, including across a cold start. */
    internal suspend fun sweepOutputs() = outputs.sweep(dao.runsWithStatus(active).mapTo(hashSetOf()) { it.id })

    /** Cold-start recovery and admission share the same lock. Safe boundaries survive process death. */
    suspend fun recover(now: Long, notificationsEnabled: Boolean = false): List<TaskRun> = writeMutex.withLock {
        if (recovered) return@withLock emptyList()
        requireTime(now)
        withContext(NonCancellable) {
            val (interrupted, cleanup) = db.withTransaction {
                val rows = dao.runsWithStatus(RunStatus.entries.filter { it.executing })
                val ended = rows.map { it.ended(RunStatus.INTERRUPTED, "", now, notificationsEnabled) }
                ended.forEach { dao.update(it) }
                ended.map { it.run() } to trimHistory()
            }
            sweepOutputs()
            recovered = true
            cleanup()
            interrupted
        }
    }

    private suspend fun editable(original: ScheduledTask): TaskRow {
        val current = dao.getTask(original.id)
        check(current != null && current.revision == original.revision &&
            current.manualAt == original.manualAt && current.nextAt == original.nextAt) {
            "Task has changed"
        }
        check(!dao.isActive(current.id, active)) { "Task is running" }
        return current
    }

    private suspend fun <T> write(action: suspend () -> T): T = writeMutex.withLock { db.withTransaction(action) }

    companion object {
        private val active = RunStatus.entries.filter { it.active }
        private const val RECENT_RUNS = 100
        private const val LAST_SUPPORTED_MILLIS = 253402300799999L // End of 9999 UTC.
        private fun newId() = UUID.randomUUID().toString()
        private fun requireTime(now: Long) = require(now in 0..LAST_SUPPORTED_MILLIS) { "Invalid task time" }
        private fun nextFor(spec: TaskSpec, now: Long): Long {
            requireTime(now)
            val next = try {
                spec.timing.nextAfter(now)
            } catch (e: DateTimeException) {
                throw IllegalArgumentException("Invalid task schedule", e)
            }
            require(next != null && next > now && next <= LAST_SUPPORTED_MILLIS) { "Task needs a future occurrence" }
            return next
        }
    }
}
