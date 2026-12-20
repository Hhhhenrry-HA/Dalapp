package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.DelegationHandoff
import com.henry.dalapp.agent.DelegationTarget
import com.henry.dalapp.agent.delegationTools as sharedDelegationTools
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.Delegation
import com.henry.dalapp.storage.DelegationStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DELEGATE_TASK_TOOL = Delegation.TOOL_NAME
internal const val LIST_ASSISTANTS_TOOL = com.henry.dalapp.agent.LIST_ASSISTANTS_TOOL
internal const val DELEGATION_STATUS_TOOL = com.henry.dalapp.agent.DELEGATION_STATUS_TOOL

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

private fun schema(vararg fields: Pair<String, String>) = buildJsonObject {
    put("type", "object")
    put("additionalProperties", false)
    put("required", JsonArray(fields.map { JsonPrimitive(it.first) }))
    put("properties", buildJsonObject {
        fields.forEach { (name, hint) -> put(name, buildJsonObject { put("type", "string"); put("description", hint) }) }
    })
}

private fun failure(reason: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
    put("ok", false); put("error", reason)
}.toString())

/** The callbacks bind to a single owner. The model never supplies a caller or a permission mode. */
internal fun delegationTools(
    owner: String,
    assistants: suspend () -> List<ConversationSummary>,
    busy: (String) -> Boolean,
    find: suspend (String) -> Delegation?,
    accept: suspend (Delegation, ConversationSummary, String) -> Boolean,
): List<AgentTool> = sharedDelegationTools(
    owner = owner,
    assistants = { assistants().filter { it.isAssistant }.map {
        DelegationTarget(it.id, it.title, it.approvalMode, it, it.hostCommands?.scope?.name, it.hostCommands?.approval)
    } },
    busy = busy,
    find = { id -> find(id)?.let {
        DelegationHandoff(it.id, it.ownerId, it.targetId, it.targetName, it.title, it.status.name, it.detail)
    } },
    accept = { item, target, task ->
        accept(Delegation(item.id, item.ownerId, item.targetId, item.targetName, item.title,
            DelegationStatus.valueOf(item.status), item.detail), target.stamp, task)
    },
)
