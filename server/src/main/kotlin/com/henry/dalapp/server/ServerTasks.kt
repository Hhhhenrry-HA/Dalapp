package com.henry.dalapp.server

import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.server.ServerEngine.Companion.error
import java.time.DateTimeException

/** Empty is the assistant's conversation. A scheduled run never reads or appends to that sequence. */
internal val HostRun.journal: String get() = if (taskId.isEmpty()) "" else id

/** Caller holds the owning assistant's admission lock. Only the daemon computes due times. */
internal class ServerTasks(private val owner: String, private val store: ServerStore, private val sharing: ServerSharing) {
    fun request(current: HostAssistant, req: HostRequest, now: Long): HostReply {
        if (req.action == "taskLog") return journal(req)
        if (req.action == "tasks") return list()
        return synchronized(sharing) { mutate(current, req, now) }
    }

    private fun mutate(current: HostAssistant, req: HostRequest, now: Long): HostReply {
        val input = req.task ?: return error("INVALID")
        if (!validUuid(input.id)) return error("INVALID")
        val tasks = store.tasks(owner)
        val saved = tasks.singleOrNull { it.id == input.id }
        if (req.action == "schedule") {
            if (saved != null) return error("STALE")
            if (input.title.isBlank() || input.title.length > HostTask.MAX_TITLE || input.title.any(Char::isISOControl) ||
                input.instruction.isBlank() || input.instruction.length > HostTask.MAX_INSTRUCTION ||
                input.revision != 1L || input.nextAt != null || input.paused || input.timing.start.length > 64 ||
                input.timing.zone.length > 128) return error("INVALID")
            if (tasks.size >= HostTask.MAX_TASKS) return error("TASK_LIMIT")
        } else if (saved == null || saved.revision != input.revision) return error("STALE")
        when (req.action) {
            "schedule", "resumeTask" -> {
                if (!input.matches(current)) return error("STALE")
                if (saved != null && !saved.paused) return error("STALE")
                // Only the confirmed model/permissions may change when resuming a paused schedule.
                val spec = saved?.copy(mode = current.mode, modelId = current.modelId, commands = current.commands,
                    paused = false, revision = saved.revision + 1) ?: input
                val next = try { spec.timing.nextAfter(now) }
                    catch (_: IllegalArgumentException) { null }
                    catch (_: DateTimeException) { null }
                    ?: return error("INVALID")
                val enabled = spec.copy(nextAt = next)
                val grant = sharing.config.grant(input.modelId) ?: return error("MODEL_UNAVAILABLE")
                if (req.modelGrant != grant) return error("STALE")
                if (saved == null) {
                    if (!store.createTask(owner, enabled)) return error("STALE")
                } else store.updateTask(owner, saved, enabled)
            }
            "pauseTask" -> {
                if (saved?.nextAt == null) return error("STALE")
                store.updateTask(owner, saved, saved.pause())
            }
            "deleteTask" -> {
                if (current.active?.taskId == input.id) return error("BUSY")
                store.updateTask(owner, checkNotNull(saved), null)
            }
            else -> return error("INVALID")
        }
        return list()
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
