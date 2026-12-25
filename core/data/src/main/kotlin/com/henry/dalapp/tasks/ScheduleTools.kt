package com.henry.dalapp.tasks

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolWorkspace
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

fun scheduleTools(
    controller: TaskController, preset: ModelPreset, mode: ApprovalMode, target: (String?) -> ToolWorkspace?,
    assistantId: String,
    now: () -> Instant = { Instant.now() },
): List<AgentTool> = AssistantSchedules<ScheduledTask>(
    host = ScheduleHost.Phone(target) { controller.notificationsEnabled },
    assistantId = assistantId, preset = preset, mode = mode, now = now,
    list = { controller.tasks.first().map { it.entry() } },
    change = { action, original, spec -> controller.change(action, original, spec)?.entry() },
).tools()

private fun ScheduledTask.entry() = ScheduleEntry(this, id, revision, spec, nextAt, dueAt)

private suspend fun TaskController.change(action: ScheduleAction, original: ScheduledTask?, spec: TaskSpec): ScheduledTask? = try {
    when (action) {
        ScheduleAction.CREATE, ScheduleAction.EDIT -> save(original, spec)
        ScheduleAction.RUN_NOW -> runNow(checkNotNull(original))
        ScheduleAction.PAUSE, ScheduleAction.RESUME -> setEnabled(checkNotNull(original), action == ScheduleAction.RESUME)
        ScheduleAction.DELETE -> { delete(checkNotNull(original)); null }
    }
} catch (e: CancellationException) {
    throw e
} catch (_: TaskQueueUnavailable) {
    throw ScheduleRejected(ScheduleIssue.SCHEDULING_UNAVAILABLE_NOT_SAVED)
} catch (e: TaskTargetUnavailable) {
    throw ScheduleRejected(when (e.issue) {
        TaskTargetIssue.ASSISTANT_MISSING -> ScheduleIssue.TASK_CHANGED_OR_MISSING
        TaskTargetIssue.APPROVAL_CHANGED -> ScheduleIssue.APPROVAL_CHANGED
        TaskTargetIssue.DEVICE_MISSING, TaskTargetIssue.DEVICE_NOT_AUTHORIZED -> ScheduleIssue.WORKSPACE_UNAVAILABLE
    })
} catch (_: IllegalArgumentException) {
    throw ScheduleRejected(ScheduleIssue.INVALID_OR_EXPIRED_SCHEDULE)
} catch (_: IllegalStateException) {
    throw ScheduleRejected(ScheduleIssue.TASK_CHANGED_OR_RUNNING)
}
