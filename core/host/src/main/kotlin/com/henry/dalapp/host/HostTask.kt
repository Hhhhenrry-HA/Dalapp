package com.henry.dalapp.host

import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.tasks.TaskKind
import com.henry.dalapp.tasks.TaskSpec
import com.henry.dalapp.tasks.forSchedule
import com.henry.dalapp.tasks.TaskTiming
import kotlinx.serialization.Serializable

const val RUN_TASK_NOW = "runTaskNow"

/** Stored by the owning assistant's server. The server advances the calendar on admission, not on completion. */
@Serializable
data class HostTask(
    val id: String,
    val title: String,
    val instruction: String,
    val timing: TaskTiming,
    val modelId: String,
    val mode: ApprovalMode,
    val nextAt: Long? = null,
    val paused: Boolean = false,
    val revision: Long = INITIAL_REVISION,
    val kind: TaskKind = TaskKind.ASSISTANT,
    val baseline: String? = null,
    val manualAt: Long? = null,
) {
    val dueAt get() = manualAt ?: nextAt.takeUnless { paused }
    fun spec(owner: String) = TaskSpec(title, kind, instruction, timing, modelId, approval = mode, assistantId = owner)
    fun confirmedFor(assistant: HostAssistant) = copy(modelId = assistant.modelId, mode = mode.forSchedule(assistant.mode))
    fun matches(assistant: HostAssistant) = modelId == assistant.modelId && mode == mode.forSchedule(assistant.mode)
    fun pause() = copy(nextAt = null, manualAt = null, paused = true, revision = revision + 1)
    override fun toString() = "HostTask(id=$id, revision=$revision)"

    companion object {
        const val INITIAL_REVISION = 1L
        const val MAX_TITLE = TaskSpec.MAX_TITLE
        const val MAX_INSTRUCTION = TaskSpec.MAX_INSTRUCTION
        const val MAX_TASKS = 32

        fun validContent(title: String, instruction: String, timing: TaskTiming) =
            TaskSpec.validContent(title, instruction) && title.none(Char::isISOControl) &&
                timing.start.length <= 64 && timing.zone.length <= 128
    }
}
