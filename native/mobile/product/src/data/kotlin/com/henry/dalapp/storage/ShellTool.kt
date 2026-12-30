package com.henry.dalapp.storage

import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.serialization.json.*

/** Receipt status is the result at the time of this call, not a live poll. */
internal enum class ShellTool(val wire: String) {
    RUN("shell"), READ("shell_output"), STOP("shell_stop");

    companion object {
        fun named(name: String) = entries.firstOrNull { it.wire == name }
    }

    fun status(value: JsonElement): ToolOutcomeStatus {
        val result = value as? JsonObject ?: return ToolOutcomeStatus.UNCONFIRMED
        val state = result.shellState()
        return when {
            this == READ && result["outputRead"] == JsonPrimitive(false) -> ToolOutcomeStatus.FAILED
            state == ShellState.UNCONFIRMED -> ToolOutcomeStatus.UNCONFIRMED
            result["ok"] == JsonPrimitive(false) -> ToolOutcomeStatus.FAILED
            result["ok"] != JsonPrimitive(true) -> ToolOutcomeStatus.UNCONFIRMED
            state == ShellState.RUNNING -> ToolOutcomeStatus.RUNNING
            state == ShellState.STOPPED -> ToolOutcomeStatus.STOPPED
            else -> ToolOutcomeStatus.SUCCEEDED
        }
    }
}

internal enum class ShellState(val wire: String) {
    RUNNING("running"), EXITED("exited"), STOPPED("stopped"), TIMED_OUT("timed_out"),
    START_FAILED("failed_to_start"), UNCONFIRMED("unconfirmed"), NOT_SENT("not_sent"),
}

internal fun JsonObject.shellState(): ShellState? {
    val code = (get("state") as? JsonPrimitive)?.contentOrNull
    return ShellState.entries.firstOrNull { it.wire == code }
}
