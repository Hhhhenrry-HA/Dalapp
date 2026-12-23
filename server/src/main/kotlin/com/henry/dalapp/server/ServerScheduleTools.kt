package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.tasks.AssistantSchedules
import com.henry.dalapp.tasks.ScheduleAction
import com.henry.dalapp.tasks.ScheduleEntry
import com.henry.dalapp.tasks.ScheduleHost
import com.henry.dalapp.tasks.ScheduleIssue
import com.henry.dalapp.tasks.ScheduleRejected
import com.henry.dalapp.tasks.TaskKind
import com.henry.dalapp.tasks.TaskSpec
import java.util.UUID

/** A live turn gets lane-bound operations. Context estimates get the same schemas without an execution capability. */
internal class ServerScheduleAccess(
    val owner: String,
    val list: suspend () -> List<HostTask>,
    val change: suspend (ScheduleAction, HostTask) -> HostReply,
)

internal fun serverScheduleTools(assistant: HostAssistant, model: ModelPreset, schedules: ServerScheduleAccess?): List<AgentTool> {
    require(model.id == assistant.modelId && (schedules == null || schedules.owner == assistant.id))
    fun access() = schedules ?: throw ScheduleRejected(ScheduleIssue.TURN_UNAVAILABLE)
    fun HostTask.entry() = ScheduleEntry(this, id, revision.toString(), TaskSpec(
        title, TaskKind.ASSISTANT, instruction, timing, modelId, approval = mode, assistantId = assistant.id,
    ), nextAt, paused = paused)
    return AssistantSchedules<HostTask>(
        host = ScheduleHost.Server(HostTask.MAX_TASKS, HostTask.Companion::validContent),
        assistantId = assistant.id, preset = model, mode = assistant.mode,
        list = { access().list().map { it.entry() } },
        change = { action, original, spec ->
            val input = HostTask(original?.id ?: UUID.randomUUID().toString(), spec.title, spec.instruction, spec.timing,
                checkNotNull(spec.presetId), spec.approval, revision = original?.revision ?: HostTask.INITIAL_REVISION)
            val reply = access().change(action, input)
            if (!reply.ok) throw ScheduleRejected(when (reply.error) {
                "STALE" -> ScheduleIssue.TASK_CHANGED_OR_MISSING
                "BUSY" -> ScheduleIssue.TASK_CHANGED_OR_RUNNING
                "INVALID" -> ScheduleIssue.INVALID_OR_EXPIRED_SCHEDULE
                "MODEL_UNAVAILABLE" -> ScheduleIssue.MODEL_UNAVAILABLE
                "TASK_LIMIT" -> ScheduleIssue.TASK_LIMIT
                else -> error(reply.error)
            })
            if (action == ScheduleAction.DELETE) null else reply.tasks.single().entry()
        },
    ).tools()
}
