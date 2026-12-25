package com.henry.dalapp.tasks

import com.henry.dalapp.agent.ApprovalMode
import kotlinx.serialization.Serializable

@Serializable enum class TaskKind {
    REMINDER, ASSISTANT, CHECK, RELEASE;

    val usesModel get() = this == ASSISTANT || this == CHECK
}

@Serializable enum class TaskNotice { ALL, ERRORS, NONE }

/** A schedule can ask more often than its owner, never less. Reconfirmation does not upgrade it. */
fun ApprovalMode.forSchedule(owner: ApprovalMode) =
    if (this == ApprovalMode.AUTO && owner == ApprovalMode.AUTO) ApprovalMode.AUTO else ApprovalMode.ASK

/** The settings of a schedule, independent of its storage revision and next occurrence. */
@Serializable
data class TaskSpec(
    val title: String,
    val kind: TaskKind,
    val instruction: String,
    val timing: TaskTiming,
    val presetId: String? = null,
    val workspaceId: String? = null, // null = the assistant's own workspace, never "follow current selection"
    val approval: ApprovalMode = ApprovalMode.ASK,
    val notice: TaskNotice = TaskNotice.ALL,
    val assistantId: String? = null,
) {
    val usesModel get() = kind.usesModel

    fun sameBaselineInput(other: TaskSpec) = kind == other.kind && assistantId == other.assistantId &&
        instruction == other.instruction && presetId == other.presetId && workspaceId == other.workspaceId

    fun validate() {
        require(validContent(title, instruction))
        require(!usesModel || (!presetId.isNullOrBlank() && (workspaceId == null || workspaceId.isNotBlank())))
        if (kind == TaskKind.RELEASE) require(validProject(instruction))
    }

    companion object {
        const val MAX_TITLE = 100
        const val MAX_INSTRUCTION = 8000
        fun validContent(title: String, instruction: String) = title.isNotBlank() && title.length <= MAX_TITLE &&
            instruction.isNotBlank() && instruction.length <= MAX_INSTRUCTION
        fun validProject(value: String) = value.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")) &&
            value.substringAfter('/') !in setOf(".", "..")
    }
}
