package com.henry.dalapp.server

import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostModelGrant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.server.ServerEngine.Companion.error
import com.henry.dalapp.tasks.ScheduleAction
import com.henry.dalapp.tasks.ScheduleIssue
import com.henry.dalapp.tasks.ScheduleRejected
import java.time.DateTimeException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Caller holds the owning assistant's admission lock. Only the daemon computes due times. */
internal class ServerTasks(private val owner: String, private val store: ServerStore, private val sharing: ServerSharing) {
    fun request(current: HostAssistant, req: HostRequest, now: Long): HostReply {
        val action = when (req.action) {
            "taskLog" -> return journal(req)
            "tasks" -> return list()
            "schedule" -> ScheduleAction.CREATE
            "pauseTask" -> ScheduleAction.PAUSE
            "resumeTask" -> ScheduleAction.RESUME
            com.henry.dalapp.host.RUN_TASK_NOW -> ScheduleAction.RUN_NOW
            "deleteTask" -> ScheduleAction.DELETE
            else -> return error("INVALID")
        }
        val input = req.task ?: return error("INVALID")
        return synchronized(sharing) {
            val result = mutate(current, action, input, req.modelGrant, now)
            if (result.ok) list() else result
        }
    }

    /** Tool preparation and commit re-enter the lane separately; approval never holds either lock. */
    fun forTurn(mutex: Mutex, runId: String, grant: HostModelGrant, current: () -> HostAssistant?): ServerScheduleAccess {
        suspend fun <T> locked(block: (HostAssistant) -> T): T = mutex.withLock {
            val context = currentCoroutineContext()
            synchronized(sharing) {
                context.ensureActive()
                val live = current()?.takeIf { it.id == owner && it.active?.id == runId }
                    ?: throw ScheduleRejected(ScheduleIssue.TURN_UNAVAILABLE)
                block(live)
            }
        }
        return ServerScheduleAccess(owner,
            list = { locked { store.tasks(owner) } },
            change = { action, input -> locked { mutate(it, action, input, grant, System.currentTimeMillis()) } },
        )
    }

    /** The phone controls and in-turn tools share validation, grants, revision checks and writes. */
    private fun mutate(current: HostAssistant, action: ScheduleAction, input: HostTask, modelGrant: HostModelGrant?, now: Long): HostReply {
        if (!validUuid(input.id)) return error("INVALID")
        val tasks = store.tasks(owner)
        val saved = tasks.singleOrNull { it.id == input.id }
        if (action == ScheduleAction.CREATE) {
            if (saved != null) return error("STALE")
            if (input.revision != HostTask.INITIAL_REVISION || input.dueAt != null || input.paused || input.baseline != null) return error("INVALID")
            if (tasks.size >= HostTask.MAX_TASKS) return error("TASK_LIMIT")
        } else if (saved == null || saved.revision != input.revision) return error("STALE")
        val next = when (action) {
            ScheduleAction.CREATE, ScheduleAction.EDIT, ScheduleAction.RESUME, ScheduleAction.RUN_NOW -> {
                if (current.active?.taskId == input.id || saved?.manualAt != null) return error("BUSY")
                if (action == ScheduleAction.RESUME && saved?.paused != true) return error("STALE")
                // A manual occurrence and a resume confirm only the execution settings of the saved instruction.
                val confirmed = saved?.confirmedFor(current)
                if (!input.matches(current) || confirmed != null && input.mode != confirmed.mode) return error("STALE")
                val spec = if (action == ScheduleAction.RESUME || action == ScheduleAction.RUN_NOW) checkNotNull(confirmed) else input
                if (!spec.kind.usesModel || !HostTask.validContent(spec.title, spec.instruction, spec.timing)) return error("INVALID")
                val grant = sharing.config.grant(spec.modelId) ?: return error("MODEL_UNAVAILABLE")
                if (modelGrant != grant) return error("STALE")
                if (spec.kind == com.henry.dalapp.tasks.TaskKind.CHECK && sharing.config.preset(spec.modelId)?.supportsTools != true)
                    return error("CHECK_REQUIRES_TOOLS")
                val baseline = saved?.takeIf { it.spec(owner).sameBaselineInput(spec.spec(owner)) }?.baseline
                val revision = if (saved == null) HostTask.INITIAL_REVISION else saved.revision + 1
                if (action == ScheduleAction.RUN_NOW) spec.copy(manualAt = now, baseline = baseline, revision = revision)
                else {
                    val due = try { spec.timing.nextAfter(now) }
                        catch (_: IllegalArgumentException) { null }
                        catch (_: DateTimeException) { null }
                        ?: return error("INVALID")
                    spec.copy(nextAt = due, manualAt = null, paused = false, baseline = baseline, revision = revision)
                }
            }
            ScheduleAction.PAUSE -> {
                if (saved?.dueAt == null) return error("STALE")
                saved.pause()
            }
            ScheduleAction.DELETE -> {
                if (current.active?.taskId == input.id) return error("BUSY")
                null
            }
        }
        if (saved == null) {
            if (!store.createTask(owner, checkNotNull(next))) return error("STALE")
        } else store.updateTask(owner, saved, next)
        return HostReply(true, tasks = listOfNotNull(next))
    }

    private fun list() = HostReply(true, tasks = store.tasks(owner), taskRuns = store.recentTasks(owner))

    private fun journal(req: HostRequest): HostReply {
        val run = store.runState(owner, req.runId)?.takeIf { it.taskId.isNotEmpty() } ?: return error("NOT_FOUND")
        val tail = store.tail(owner, run.journal)
        val before = req.before
        if (req.after != null || before != null && before !in 1L..(tail + 1)) return error("CURSOR_INVALID")
        val page = store.page(owner, null, before, tail, run.journal)
        return HostReply(true, run = run.copy(detail = run.detail.take(8_000)), messages = page.rows,
            firstSequence = page.first, lastSequence = page.last, hasEarlier = page.earlier, hasLater = page.later)
    }
}
