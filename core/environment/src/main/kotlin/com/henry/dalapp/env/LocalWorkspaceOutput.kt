package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.serialization.json.*

internal val EnvironmentKind.outputField: String? get() = when (this) {
    EnvironmentKind.LOCAL_WORKSPACE -> "localWorkspaceOutputs"
    EnvironmentKind.SERVER_WORKSPACE -> "serverWorkspaceOutputs"
    EnvironmentKind.SSH_REMOTE -> null
}

/** The owner is selected by the host, never by the text of a path. */
fun localWorkspaceOutputs(receipt: AgentMessage) = workspaceOutputs(receipt, EnvironmentKind.LOCAL_WORKSPACE)
fun serverWorkspaceOutputs(receipt: AgentMessage) = workspaceOutputs(receipt, EnvironmentKind.SERVER_WORKSPACE)

private fun workspaceOutputs(receipt: AgentMessage, owner: EnvironmentKind): List<String> {
    if (receipt.role != MessageRole.TOOL || receipt.isError || receipt.toolStatus != ToolOutcomeStatus.SUCCEEDED ||
        receipt.toolName !in setOf(ToolNames.WRITE, ToolNames.APPLY_PATCH, ToolNames.MOVE)) return emptyList()
    val json = runCatching { Json.parseToJsonElement(receipt.content) as? JsonObject }.getOrNull() ?: return emptyList()
    if (json["ok"] != JsonPrimitive(true) || json["scope"] != JsonPrimitive(WORKSPACE_SCOPE)) return emptyList()
    if ("workspace" in json && json["workspace"] != JsonPrimitive(LOCAL_WORKSPACE_ID)) return emptyList()
    val paths = json[owner.outputField ?: return emptyList()] as? JsonArray ?: return emptyList()
    return paths.mapNotNull { value ->
        val path = value.patchString() ?: return@mapNotNull null
        runCatching { relativePath(path) }.getOrNull()
    }.distinct()
}
