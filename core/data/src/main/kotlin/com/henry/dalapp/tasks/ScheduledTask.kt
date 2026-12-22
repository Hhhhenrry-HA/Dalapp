package com.henry.dalapp.tasks

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.isConfirmedStoppedOutput
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable enum class TaskKind { REMINDER, ASSISTANT, CHECK, RELEASE }
@Serializable enum class TaskNotice { ALL, ERRORS, NONE }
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

@Serializable
data class TaskSpec(
    val title: String,
    val kind: TaskKind,
    val instruction: String,
    val timing: TaskTiming,
    val presetId: String? = null,
    val workspaceId: String? = null, // null = phone, never "follow current selection"
    val approval: ApprovalMode = ApprovalMode.ASK,
    val notice: TaskNotice = TaskNotice.ALL,
    val assistantId: String? = null,
) {
    val usesModel get() = kind == TaskKind.ASSISTANT || kind == TaskKind.CHECK

    fun validate() {
        require(title.isNotBlank() && title.length <= MAX_TITLE && instruction.isNotBlank() && instruction.length <= MAX_INSTRUCTION)
        require(!usesModel || (!presetId.isNullOrBlank() && (workspaceId == null || workspaceId.isNotBlank())))
        if (kind == TaskKind.RELEASE) require(validProject(instruction))
    }

    companion object {
        const val MAX_TITLE = 100
        const val MAX_INSTRUCTION = 8000
        fun validProject(value: String) = value.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")) &&
            value.substringAfter('/') !in setOf(".", "..")
    }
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
