package com.henry.dalapp.tasks

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.isConfirmedStoppedOutput
import kotlinx.coroutines.flow.Flow

enum class RunStatus { RUNNING, APPROVAL, CONTINUING, SUCCEEDED, QUIET, FAILED, INTERRUPTED, STOPPED;
    val executing get() = this == RUNNING || this == APPROVAL
    val active get() = executing || this == CONTINUING
}

/** A terminal receipt may cross a window even when the command did not succeed. */
fun AgentMessage.canResumeTask(): Boolean = when (toolStatus) {
    ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.FAILED, ToolOutcomeStatus.SKIPPED -> true
    ToolOutcomeStatus.STOPPED -> isConfirmedStoppedOutput()
    else -> false
}

data class ScheduledTask(
    val id: String,
    val revision: String,
    val spec: TaskSpec,
    val nextAt: Long?,
    val manualAt: Long? = null,
    val baseline: String? = null,
    val conversationId: String? = null,
) {
    val dueAt get() = manualAt ?: nextAt
}

data class TaskRun(
    val id: String,
    val taskId: String,
    val title: String,
    val startedAt: Long,
    val status: RunStatus,
    val conversationId: String? = null,
    val detail: String = "",
    val finishedAt: Long? = null,
    val cursor: String? = null,
) {
    val active get() = status.active
}

enum class TaskTargetIssue { ASSISTANT_MISSING, DEVICE_MISSING, DEVICE_NOT_AUTHORIZED }

class TaskTargetUnavailable(val issue: TaskTargetIssue) : IllegalStateException(issue.name)

class TaskQueueUnavailable(cause: Exception) : Exception(cause)

/** The UI and chat use the same mutations, including optimistic checks against stale editors. */
interface TaskController {
    val notificationsEnabled: Boolean
    val tasks: Flow<List<ScheduledTask>>
    val runs: Flow<List<TaskRun>>
    suspend fun save(original: ScheduledTask?, spec: TaskSpec): ScheduledTask
    suspend fun setEnabled(original: ScheduledTask, enabled: Boolean): ScheduledTask
    suspend fun runNow(original: ScheduledTask): ScheduledTask
    suspend fun delete(original: ScheduledTask)
    fun stop(runId: String)
}
