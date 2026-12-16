package com.henry.dalapp.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.agent.SKILL_READ_TOOL_NAME
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.ToolNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Composable
internal fun toolAction(name: String): String = when (name) {
    ToolNames.READ -> stringResource(R.string.tool_read)
    ToolNames.WRITE -> stringResource(R.string.tool_write)
    ToolNames.EDIT -> stringResource(R.string.tool_edit)
    ToolNames.LIST_DIR -> stringResource(R.string.tool_list_dir)
    ToolNames.GLOB -> stringResource(R.string.tool_glob)
    ToolNames.GREP -> stringResource(R.string.tool_grep)
    ToolNames.SHELL -> stringResource(R.string.tool_shell)
    ToolNames.MEMORY_LIST -> stringResource(R.string.tool_memory_list)
    ToolNames.MEMORY_READ -> stringResource(R.string.tool_memory_read)
    ToolNames.MEMORY_WRITE -> stringResource(R.string.tool_memory_write)
    ToolNames.MEMORY_SEARCH -> stringResource(R.string.tool_memory_search)
    SKILL_READ_TOOL_NAME -> stringResource(R.string.tool_skill_read)
    "web_search" -> stringResource(R.string.tool_web_search)
    "web_fetch" -> stringResource(R.string.tool_web_fetch)
    "image_generate" -> stringResource(R.string.tool_image_generate)
    "" -> stringResource(R.string.tool_other)
    else -> name
}

@Composable
internal fun ToolOutcomeStatus.label() = stringResource(when (this) {
    ToolOutcomeStatus.PENDING -> R.string.tool_pending
    ToolOutcomeStatus.AWAITING_APPROVAL -> R.string.tool_waiting
    ToolOutcomeStatus.RUNNING -> R.string.tool_running
    ToolOutcomeStatus.SUCCEEDED -> R.string.tool_complete
    ToolOutcomeStatus.FAILED -> R.string.tool_failed
    ToolOutcomeStatus.SKIPPED -> R.string.tool_rejected
    ToolOutcomeStatus.STOPPED -> R.string.tool_stopped
    ToolOutcomeStatus.UNCONFIRMED -> R.string.tool_unconfirmed
})

@Composable
internal fun ToolActivity.headline(): String {
    val step = current ?: issues.singleOrNull() ?: steps.singleOrNull()
    return when {
        step?.status == ToolOutcomeStatus.RUNNING -> stringResource(R.string.tool_in_progress, toolAction(step.name))
        step != null -> stringResource(R.string.tool_action_status, toolAction(step.name), step.status.label())
        succeeded -> stringResource(R.string.tool_success_count, steps.size)
        else -> stringResource(R.string.tool_count, steps.size)
    }
}

@Composable
internal fun ToolActivity.supportingText(): String? {
    val counts = issues.groupingBy { it.status }.eachCount()
    val notices = mutableListOf<String>()
    if (issues.size > 1 || current != null) {
        for ((status, count) in counts) notices += stringResource(R.string.tool_status_count, count, status.label())
    }
    if (steps.size > 1 && (issues.size == 1 || current != null)) notices += stringResource(R.string.tool_count, steps.size)
    if (notices.isNotEmpty()) return notices.joinToString(" · ")
    val ms = elapsedMs ?: return null
    return when {
        ms < 1000 -> stringResource(R.string.tool_duration_ms, ms)
        ms < 60_000 -> stringResource(R.string.tool_duration_seconds, ms / 1000.0)
        else -> stringResource(R.string.tool_duration_minutes, ms / 60_000, ms / 1000 % 60)
    }
}

/** Never put commands, file contents, URLs or arbitrary extension arguments in a timeline row. */
internal fun ToolStep.target(): String? {
    val field = when (name) {
        ToolNames.READ, ToolNames.WRITE, ToolNames.EDIT, ToolNames.LIST_DIR,
        ToolNames.MEMORY_READ, ToolNames.MEMORY_WRITE -> "path"
        SKILL_READ_TOOL_NAME -> "id"
        else -> return null
    }
    val args = call?.argumentsJson ?: return null
    val obj = try {
        Json.parseToJsonElement(args) as? JsonObject
    } catch (_: IllegalArgumentException) {
        // Partial or invalid arguments are available verbatim in details.
        null
    }
    return (obj?.get(field) as? JsonPrimitive)?.contentOrNull?.trim()?.trimEnd('/')
        ?.substringAfterLast('/')?.substringAfterLast('\\')?.takeUnless { it.isBlank() || it == "." }
}
