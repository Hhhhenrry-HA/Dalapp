package com.henry.dalapp.feature.chat

import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.feature.chat.browser.label

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.SKILL_READ_TOOL_NAME
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.UpdateProfileTool
import com.henry.dalapp.env.MEMORY_SCOPE
import com.henry.dalapp.env.SHARED_SCOPE
import com.henry.dalapp.env.ToolNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

@Composable
internal fun toolAction(name: String, memory: String? = null): String {
    val action = toolActionName(name)
    val label = when (memory) {
        MEMORY_SCOPE -> R.string.tool_file_memory
        SHARED_SCOPE -> R.string.tool_file_shared
        else -> return action
    }
    return stringResource(R.string.tool_file_scoped_action, stringResource(label), action)
}

private val profileLabels = mapOf(
    UpdateProfileTool.NAME to DesignR.string.persona_name,
    UpdateProfileTool.IDENTITY to DesignR.string.persona_identity,
    UpdateProfileTool.SOUL to DesignR.string.persona_soul,
    UpdateProfileTool.GENDER to DesignR.string.persona_gender,
    UpdateProfileTool.APPEARANCE to DesignR.string.persona_appearance,
    UpdateProfileTool.USER to R.string.tool_profile_user,
)

internal data class ProfileChange(val label: Int, val before: String, val after: String)

/** Approval is for the prepared replacement, not the (possibly unnormalised) tool arguments. */
internal fun profileChangePreview(fields: JsonObject?): List<ProfileChange> {
    if (fields == null) return emptyList()
    val before = fields[UpdateProfileTool.BEFORE] as? JsonObject ?: return emptyList()
    if (before.keys != fields.keys - UpdateProfileTool.BEFORE) return emptyList()
    return before.keys.map { key ->
        ProfileChange(profileLabels[key] ?: return emptyList(), before.text(key) ?: return emptyList(),
            fields.text(key) ?: return emptyList())
    }
}

@Composable
internal fun profileChangesText(fields: JsonObject): String {
    val rows = mutableListOf<String>()
    for ((key, label) in profileLabels) {
        val value = fields.text(key) ?: continue
        rows += stringResource(label) + "\n" + value.ifBlank { stringResource(R.string.tool_profile_clear) }
    }
    return rows.joinToString("\n\n")
}

@Composable
private fun toolActionName(name: String): String = when (name) {
    com.henry.dalapp.tasks.LIST_TASKS -> stringResource(R.string.local_tasks_list)
    com.henry.dalapp.tasks.SCHEDULE_TASK -> stringResource(R.string.local_tasks_manage)
    com.henry.dalapp.tasks.REPORT_TASK -> stringResource(R.string.local_tasks_report)
    DELEGATE_TASK_TOOL -> stringResource(R.string.assistant_delegate_action)
    com.henry.dalapp.agent.CANCEL_CONTINUATIONS_TOOL -> stringResource(R.string.continuation_cancel)
    DELEGATION_STATUS_TOOL -> stringResource(R.string.assistant_delegate_status_action)
    LIST_ASSISTANTS_TOOL -> stringResource(R.string.assistant_list_action)
    UpdateProfileTool.TOOL_NAME -> stringResource(R.string.tool_update_profile)
    com.henry.dalapp.agent.GROUP_REPLY -> stringResource(R.string.group_ask_members)
    com.henry.dalapp.agent.LIST_CONVERSATIONS -> stringResource(R.string.tool_list_conversations)
    com.henry.dalapp.agent.SEARCH_MESSAGES -> stringResource(R.string.tool_search_messages)
    com.henry.dalapp.agent.READ_MESSAGES -> stringResource(R.string.tool_read_messages)
    com.henry.dalapp.agent.TURN_ATTACHMENT_TOOL_NAME -> stringResource(R.string.tool_read_attachment)
    com.henry.dalapp.agent.TASK_PLAN_TOOL_NAME -> stringResource(R.string.plan_update)
    ToolNames.READ -> stringResource(R.string.tool_read)
    ToolNames.READ_IMAGE -> stringResource(R.string.tool_read_image)
    com.henry.dalapp.agent.IMPORT_ATTACHMENT_TOOL_NAME -> stringResource(R.string.tool_import_attachment)
    ToolNames.READ_OFFICE -> stringResource(R.string.tool_read_office)
    ToolNames.EDIT_OFFICE -> stringResource(R.string.tool_edit_office)
    ToolNames.PRESENT -> stringResource(R.string.tool_present)
    "workspace_runtime" -> stringResource(R.string.tool_runtime)
    "run_javascript" -> stringResource(R.string.tool_javascript)
    ToolNames.WRITE -> stringResource(R.string.tool_write)
    ToolNames.APPLY_PATCH -> stringResource(R.string.tool_apply_patch)
    ToolNames.MOVE -> stringResource(R.string.tool_move)
    ToolNames.DELETE -> stringResource(R.string.tool_delete)
    ToolNames.LS -> stringResource(R.string.tool_list_dir)
    ToolNames.GLOB -> stringResource(R.string.tool_glob)
    ToolNames.GREP -> stringResource(R.string.tool_grep)
    ToolNames.SHELL -> stringResource(R.string.tool_shell)
    com.henry.dalapp.env.SHELL_OUTPUT -> stringResource(R.string.command_read)
    com.henry.dalapp.env.SHELL_STOP -> stringResource(R.string.command_stop)
    SKILL_READ_TOOL_NAME -> stringResource(R.string.tool_skill_read)
    com.henry.dalapp.agent.SKILL_SAVE_TOOL_NAME -> stringResource(R.string.tool_skill_save)
    com.henry.dalapp.agent.WEB_SEARCH_TOOL -> stringResource(R.string.tool_web_search)
    com.henry.dalapp.agent.WEB_FETCH_TOOL -> stringResource(R.string.tool_web_fetch)
    com.henry.dalapp.agent.WEB_READ_MORE_TOOL -> stringResource(R.string.tool_web_read_more)
    com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME -> stringResource(R.string.tool_image_generate)
    com.henry.dalapp.agent.GENERATE_SPEECH_TOOL -> stringResource(R.string.tool_generate_speech)
    DeliverResponseProtocol.READ_REQUIREMENTS_TOOL -> stringResource(R.string.tool_deliver_read_requirements)
    DeliverResponseProtocol.REQUEST_APPROVAL_TOOL -> stringResource(R.string.tool_deliver_request_approval)
    DeliverResponseProtocol.DELIVER_RESPONSE_TOOL -> stringResource(R.string.tool_deliver_response)
    "" -> stringResource(R.string.tool_other)
    else -> if (com.henry.dalapp.agent.isMcpTool(name)) stringResource(R.string.tool_mcp)
        else com.henry.dalapp.feature.chat.browser.BrowserOp.named(name)?.let { stringResource(it.label) } ?: name
}

@Composable
internal fun ToolOutcomeStatus.label() = stringResource(when (this) {
    ToolOutcomeStatus.PENDING -> R.string.tool_pending
    ToolOutcomeStatus.AWAITING_APPROVAL -> DesignR.string.status_waiting_for_you
    ToolOutcomeStatus.RUNNING -> R.string.tool_running
    ToolOutcomeStatus.SUCCEEDED -> R.string.tool_complete
    ToolOutcomeStatus.FAILED -> R.string.tool_failed
    ToolOutcomeStatus.SKIPPED -> R.string.tool_rejected
    ToolOutcomeStatus.STOPPED -> R.string.tool_stopped
    ToolOutcomeStatus.UNCONFIRMED -> R.string.tool_unconfirmed
})

// Key by the receipt inputs, not by the rebuilt step or streaming batch.
@Composable
internal fun rememberPartialWebFetch(step: ToolStep): PartialWebFetch? =
    remember(step.name, step.status, step.receipt) { step.partialWebFetch() }

@Composable
internal fun PartialWebFetch.label(): String =
    stringResource(R.string.tool_web_fetch_partial, succeeded, failed)

@Composable
internal fun ToolActivity.durationLabel(): String? {
    val ms = elapsedMs ?: return null
    return when {
        ms < 1000 -> stringResource(R.string.tool_duration_ms, ms)
        ms < 60_000 -> stringResource(R.string.tool_duration_seconds, ms / 1000.0)
        else -> stringResource(R.string.tool_duration_minutes, ms / 60_000, ms / 1000 % 60)
    }
}

internal fun String?.toolJson(): JsonObject? = this?.let {
    runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
}

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.flag(key: String): Boolean = get(key) == JsonPrimitive(true)
internal fun JsonObject.number(key: String): Int? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
internal fun JsonObject.count(key: String): Long? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
internal fun JsonObject.objects(key: String): List<JsonObject> = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
internal fun JsonObject.strings(key: String): List<String> = (get(key) as? JsonArray).orEmpty().mapNotNull {
    (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content
}

internal fun isFileTool(name: String): Boolean = when (name) {
    ToolNames.LS, ToolNames.GLOB, ToolNames.GREP, ToolNames.READ, ToolNames.READ_IMAGE,
    ToolNames.WRITE, ToolNames.APPLY_PATCH, ToolNames.MOVE, ToolNames.DELETE -> true
    else -> false
}

internal fun isProductTool(name: String): Boolean = when (name) {
    com.henry.dalapp.agent.IMPORT_ATTACHMENT_TOOL_NAME, ToolNames.READ_OFFICE, ToolNames.EDIT_OFFICE, ToolNames.PRESENT -> true
    else -> false
}

internal fun isCommandTool(name: String) = name == ToolNames.SHELL || name == com.henry.dalapp.env.SHELL_OUTPUT ||
    name == com.henry.dalapp.env.SHELL_STOP || name == "workspace_runtime"

internal fun isWorkspaceTool(name: String): Boolean =
    isFileTool(name) || isCommandTool(name) || isProductTool(name) || name == "run_javascript"

internal fun memoryScope(name: String, args: JsonObject?, receipt: JsonObject? = null): String? =
    (receipt?.text("scope") ?: args?.text("scope"))?.takeIf { isFileTool(name) && (it == MEMORY_SCOPE || it == SHARED_SCOPE) }

internal data class WorkspaceToolTarget(val id: String, val recordedName: String?)

/** Use only the recorded route, prepared preview or receipt; never infer a past target from current settings. */
internal fun workspaceToolTarget(name: String, args: JsonObject?, snapshot: JsonObject?): WorkspaceToolTarget? {
    if (!isWorkspaceTool(name) || memoryScope(name, args, snapshot) != null) return null
    val id = snapshot?.text("workspace")?.takeIf(String::isNotBlank)
    val recordedName = snapshot?.text("workspaceName")?.takeIf(String::isNotBlank)
    if (id != null) return WorkspaceToolTarget(id, recordedName)
    return args?.text("workspace")?.takeIf(String::isNotBlank)?.let { WorkspaceToolTarget(it, null) }
}

@Composable
internal fun WorkspaceToolTarget.label(): String = recordedName?.let { stringResource(R.string.tool_workspace_target, it) }
    ?: stringResource(R.string.tool_workspace_requested, id)

internal data class ToolPlace(val memory: String?, val workspace: WorkspaceToolTarget?)

@Composable
internal fun rememberToolPlace(step: ToolStep): ToolPlace = remember(step.name, step.call, step.receipt) {
    val args = if (isWorkspaceTool(step.name)) step.call?.argumentsJson.toolJson() else null
    val snapshot = if (isWorkspaceTool(step.name)) {
        step.receipt?.content.toolJson() ?: step.call?.workspace?.receiptFields()
    } else null
    ToolPlace(memoryScope(step.name, args, snapshot), workspaceToolTarget(step.name, args, snapshot))
}

@Composable
internal fun officeEditReview(request: JsonObject): String {
    val extension = request.text("path")?.substringAfterLast('.')?.lowercase()
    val sections = mutableListOf<String>()
    for (change in request.objects("changes")) {
        val id = change.text("id") ?: return request.toString()
        val previous = change.text("expected") ?: return request.toString()
        val replacement = change.text("text")
        val fields = mutableListOf(when (extension) {
            "pptx" -> stringResource(R.string.tool_slide_item, change.number("page") ?: return request.toString(), id)
            "docx" -> stringResource(R.string.tool_paragraph_item, id)
            "xlsx" -> stringResource(R.string.tool_cell_item, id.substringBefore(':'), id.substringAfter(':'))
            else -> return request.toString()
        })
        fields += if (replacement != null) stringResource(R.string.tool_change_text, previous, replacement) else previous
        for ((key, value) in change) {
            val label = when (key) {
                "page", "id", "expected", "text" -> continue
                "color" -> R.string.tool_change_color
                "fontSize" -> R.string.tool_change_size
                "x" -> R.string.tool_change_x
                "y" -> R.string.tool_change_y
                "width" -> R.string.tool_change_width
                "height" -> R.string.tool_change_height
                else -> return request.toString()
            }
            fields += stringResource(label, (value as? JsonPrimitive)?.content ?: return request.toString())
        }
        sections += fields.joinToString("\n")
    }
    return sections.joinToString("\n\n").ifBlank { request.toString() }
}

internal enum class FileEffect { CREATE, UPDATE, DELETE, MOVE, WRITE }
internal data class FileChange(val effect: FileEffect, val path: String, val destination: String? = null)
internal data class FileApprovalPreview(val changes: List<FileChange>, val mayOverwrite: Boolean)

internal fun JsonObject.patchChanges(): List<FileChange> = objects("changes").mapNotNull { change ->
    val path = change.text("path") ?: return@mapNotNull null
    when (change.text("action")) {
        "add" -> FileChange(FileEffect.CREATE, path)
        "update" -> FileChange(FileEffect.UPDATE, path)
        "delete" -> FileChange(FileEffect.DELETE, path)
        "move" -> FileChange(FileEffect.MOVE, change.text("fromPath") ?: return@mapNotNull null, change.text("toPath"))
        else -> null
    }
}

internal fun fileApprovalPreview(name: String, args: JsonObject, preview: JsonObject? = null): FileApprovalPreview? {
    fun field(key: String) = preview?.text(key) ?: args.text(key)
    fun change(effect: FileEffect) = listOfNotNull(field("path")?.let { FileChange(effect, it) })
    val changes = when (name) {
        ToolNames.WRITE -> change(if (preview?.flag("created") == true) FileEffect.CREATE else FileEffect.WRITE)
        ToolNames.DELETE -> change(FileEffect.DELETE)
        ToolNames.MOVE -> listOfNotNull(field("fromPath")?.let { FileChange(FileEffect.MOVE, it, field("toPath")) })
        ToolNames.APPLY_PATCH -> preview?.takeIf { "changes" in it }?.patchChanges() ?: args.objects("files").flatMap { file ->
            val path = file.text("path") ?: return@flatMap emptyList()
            val destination = file.text("moveTo")
            buildList {
                if (file.flag("delete")) add(FileChange(FileEffect.DELETE, path))
                if (file.text("content") != null) add(FileChange(FileEffect.CREATE, path))
                if (destination != null) add(FileChange(FileEffect.MOVE, path, destination))
                if (file.objects("edits").isNotEmpty()) add(FileChange(FileEffect.UPDATE, destination ?: path))
            }
        }
        else -> return null
    }
    val overwrite = preview?.get("overwritten")?.let { it == JsonPrimitive(true) }
        ?: (name == ToolNames.WRITE || (name == ToolNames.MOVE && args.flag("overwrite")))
    return FileApprovalPreview(changes, overwrite)
}

@Composable
internal fun FileChange.label(): String = if (effect == FileEffect.MOVE && destination != null) {
    stringResource(R.string.tool_file_move_path, path, destination)
} else {
    stringResource(when (effect) {
        FileEffect.CREATE -> R.string.tool_file_create_path
        FileEffect.UPDATE -> R.string.tool_file_update_path
        FileEffect.DELETE -> R.string.tool_file_delete_path
        FileEffect.MOVE -> R.string.tool_file_move_source
        FileEffect.WRITE -> R.string.tool_file_write_path
    }, path)
}

/** Only historical/established display names, never a full path or arbitrary argument. */
internal fun ToolStep.target(): String? {
    val field = when (name) {
        ToolNames.READ, ToolNames.WRITE -> "path"
        SKILL_READ_TOOL_NAME, com.henry.dalapp.agent.SKILL_SAVE_TOOL_NAME -> "id"
        else -> return null
    }
    val args = call?.argumentsJson.toolJson()
    if (memoryScope(name, args) != null) return null
    return args?.text(field)?.trim()?.trimEnd('/')
        ?.substringAfterLast('/')?.substringAfterLast('\\')?.takeUnless { it.isBlank() || it == "." }
}
