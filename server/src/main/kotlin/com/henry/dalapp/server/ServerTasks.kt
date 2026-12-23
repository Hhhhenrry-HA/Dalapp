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
            if (input.revision != HostTask.INITIAL_REVISION || input.nextAt != null || input.paused) return error("INVALID")
            if (tasks.size >= HostTask.MAX_TASKS) return error("TASK_LIMIT")
        } else if (saved == null || saved.revision != input.revision) return error("STALE")
        val next = when (action) {
            ScheduleAction.CREATE, ScheduleAction.EDIT, ScheduleAction.RESUME -> {
                if (!input.matches(current)) return error("STALE")
                if (action == ScheduleAction.RESUME && saved?.paused != true) return error("STALE")
                if (action == ScheduleAction.EDIT && current.active?.taskId == input.id) return error("BUSY")
                // Resume confirms execution settings only. Never apply other fields from a client's copy.
                val spec = if (action == ScheduleAction.RESUME) checkNotNull(saved).copy(mode = current.mode, modelId = current.modelId)
                    else input
                if (!HostTask.validContent(spec.title, spec.instruction, spec.timing)) return error("INVALID")
                val due = try { spec.timing.nextAfter(now) }
                    catch (_: IllegalArgumentException) { null }
                    catch (_: DateTimeException) { null }
                    ?: return error("INVALID")
                val grant = sharing.config.grant(input.modelId) ?: return error("MODEL_UNAVAILABLE")
                if (modelGrant != grant) return error("STALE")
                spec.copy(nextAt = due, paused = false, revision = if (saved == null) spec.revision else saved.revision + 1)
            }
            ScheduleAction.PAUSE -> {
                if (saved?.nextAt == null) return error("STALE")
                saved.pause()
            }
            ScheduleAction.DELETE -> {
                if (current.active?.taskId == input.id) return error("BUSY")
                null
            }
            ScheduleAction.RUN_NOW -> return error("INVALID")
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
