package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.Delegation
import com.henry.dalapp.storage.DelegationStatus
import com.henry.dalapp.storage.DelegationStore
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DELEGATE_TASK_TOOL = Delegation.TOOL_NAME
internal const val LIST_ASSISTANTS_TOOL = "list_assistants"
internal const val DELEGATION_STATUS_TOOL = "delegation_status"

/** The runner invokes one tool at a time. Transfer the reservation only after its exact
 * receipt was durably appended, so a failed write cannot launch an invisible side effect. */
internal class PendingHandoff(
    val item: Delegation,
    val target: ConversationSummary,
    val instruction: String,
    val release: () -> Unit,
)

internal fun setupHostTool(open: (String) -> Boolean) = object : AgentTool {
    override val definition = ToolDefinition("open_dalapp_setup",
        "Open the phone's installation wizard when the user asks to install Dalapp on a server. The user chooses a saved SSH device, verifies its identity and confirms the installation and model sharing. Returns opened, not an installation result.",
        schema("device" to "Device name as given by the user, or an empty string to let them choose."))
    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        val name = (arguments["device"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (name == null || arguments.size != 1) return failure("invalid_device")
        val opened = open(name)
        return ToolExecutionResult(if (opened) ToolOutcomeStatus.SUCCEEDED else ToolOutcomeStatus.FAILED,
            buildJsonObject { put("opened", opened) }.toString())
    }
}

private const val MAX_TITLE = 100
private const val MAX_TASK = 8_000

private fun schema(vararg fields: Pair<String, String>) = buildJsonObject {
    put("type", "object")
    put("additionalProperties", false)
    put("required", JsonArray(fields.map { JsonPrimitive(it.first) }))
    put("properties", buildJsonObject {
        fields.forEach { (name, hint) -> put(name, buildJsonObject { put("type", "string"); put("description", hint) }) }
    })
}

private fun JsonObject.argument(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }
    ?.content?.trim()?.takeIf { it.isNotEmpty() }

private fun failure(reason: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
    put("ok", false); put("error", reason)
}.toString())

private fun receipt(item: Delegation) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
    put("ok", true)
    put("id", item.id)
    put("targetId", item.targetId)
    put("targetName", item.targetName)
    put("title", item.title)
    put("status", item.status.name.lowercase())
    if (item.detail.isNotBlank()) put("detail", item.detail)
}.toString())

/** The callbacks bind to a single owner. The model never supplies a caller or a permission mode. */
internal fun delegationTools(
    owner: String,
    assistants: suspend () -> List<ConversationSummary>,
    busy: (String) -> Boolean,
    find: suspend (String) -> Delegation?,
    accept: suspend (Delegation, ConversationSummary, String) -> Boolean,
): List<AgentTool> {
    suspend fun others() = assistants().filter { it.isAssistant && it.id != owner }
    val list = object : AgentTool {
        override val definition = ToolDefinition(LIST_ASSISTANTS_TOOL,
            "List other Dalapp assistants by id, name and busy state. Hosted names include their device; busy includes unreachable assistants. Use the id for $DELEGATE_TASK_TOOL. If a requested name is ambiguous, ask which assistant to use.", schema())
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            if (arguments.isNotEmpty()) return failure("unexpected_arguments")
            val rows = others().map { item -> buildJsonObject {
                put("id", item.id); put("name", item.title); put("busy", busy(item.id))
            } }
            return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
                put("ok", true); put("assistants", JsonArray(rows))
            }.toString())
        }
    }
    val delegate = object : AgentTool {
        override val definition = ToolDefinition(DELEGATE_TASK_TOOL,
            "Assign one independent part of the request to another assistant so you can continue while they work. Their chat receives your name, title and task; include necessary context, constraints and the deliverable. " +
                "They work with their own history, tools and approvals. A queued receipt gives id, targetId, targetName and title, not a result. " +
                "Send independent handoffs together, then reply without waiting or polling. If busy, the task was not queued.",
            schema("targetId" to "Assistant id from $LIST_ASSISTANTS_TOOL.", "title" to "Short activity label on one line, up to $MAX_TITLE characters.",
                "task" to "Self-contained instruction, up to $MAX_TASK characters. Share only what the task requires."), readOnly = false)

        override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

        override suspend fun prepare(arguments: JsonObject): PreparedTool {
            val id = arguments.argument("targetId")
            val title = arguments.argument("title")
            val task = arguments.argument("task")
            if (arguments.size != 3 || id == null || title == null || title.length > MAX_TITLE || title.any(Char::isISOControl) ||
                task == null || task.length > MAX_TASK) return PreparedTool(failure("invalid_handoff"))
            val target = others().singleOrNull { it.id == id } ?: return PreparedTool(failure("assistant_not_found"))
            if (busy(id)) return PreparedTool(failure("assistant_busy"))
            val preview = buildJsonObject {
                put("targetName", target.title); put("targetId", id); put("title", title); put("task", task)
                put("approval", target.approvalMode.name.lowercase())
            }
            return PreparedTool(preview) {
                val item = Delegation(UUID.randomUUID().toString(), owner, id, target.title, title, DelegationStatus.QUEUED)
                if (accept(item, target, task)) receipt(item) else failure("assistant_busy_or_changed")
            }
        }
    }
    val status = object : AgentTool {
        override val definition = ToolDefinition(DELEGATION_STATUS_TOOL,
            "Check a handoff you issued when the user asks for progress or you need its result. " +
                "Status is queued, running, approval, succeeded, failed, interrupted or stopped. " +
                "Succeeded means a reply was returned, not that every requested action succeeded. Check detail (up to ${DelegationStore.MAX_DETAIL} characters) for the answer or issue.",
            schema("id" to "Handoff id from the $DELEGATE_TASK_TOOL receipt."))
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val id = arguments.argument("id") ?: return failure("missing_id")
            if (arguments.size != 1) return failure("unexpected_arguments")
            val item = find(id)?.takeIf { it.ownerId == owner } ?: return failure("handoff_not_found")
            return receipt(item)
        }
    }
    return listOf(list, delegate, status)
}
