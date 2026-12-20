package com.henry.dalapp.host

import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.tasks.TaskTiming
import kotlinx.serialization.Serializable

/** Stored by the owning assistant's server. The server advances the calendar on admission, not on completion. */
@Serializable
data class HostTask(
    val id: String,
    val title: String,
    val instruction: String,
    val timing: TaskTiming,
    val modelId: String,
    val mode: ApprovalMode,
    val commands: HostCommands,
    val nextAt: Long? = null,
    val paused: Boolean = false,
    val revision: Long = 1,
) {
    fun matches(assistant: HostAssistant) = modelId == assistant.modelId && mode == assistant.mode && commands == assistant.commands
    fun pause() = copy(nextAt = null, paused = true, revision = revision + 1)
    override fun toString() = "HostTask(id=$id, revision=$revision)"

    companion object {
        const val MAX_TITLE = 100
        const val MAX_INSTRUCTION = 8_000
        const val MAX_TASKS = 32
    }
}
