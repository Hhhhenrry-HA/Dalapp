package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.serialization.json.*
import java.io.File

fun localWorkspaceRoot(filesDir: File): File = File(filesDir, "workspace")

internal const val LOCAL_WORKSPACE_OUTPUTS = "localWorkspaceOutputs"

/** Only successful local mutations mark deliverables. An ordinary path or a memory/SSH receipt is not a grant. */
fun localWorkspaceOutputs(receipt: AgentMessage): List<String> {
    if (receipt.role != MessageRole.TOOL || receipt.isError || receipt.toolStatus != ToolOutcomeStatus.SUCCEEDED ||
        receipt.toolName !in setOf(ToolNames.WRITE, ToolNames.EDIT, ToolNames.APPLY_PATCH, ToolNames.MOVE)) return emptyList()
    val json = runCatching { Json.parseToJsonElement(receipt.content) as? JsonObject }.getOrNull() ?: return emptyList()
    if (json["ok"] != JsonPrimitive(true)) return emptyList()
    if ("workspace" in json && json["workspace"] != JsonPrimitive(LOCAL_WORKSPACE_ID)) return emptyList()
    val paths = when {
        json["scope"] == JsonPrimitive(WORKSPACE_SCOPE) -> json[LOCAL_WORKSPACE_OUTPUTS] as? JsonArray ?: return emptyList()
        // Pre-scope write/edit receipts only carried a single, explicitly local output marker.
        "scope" !in json && (receipt.toolName == ToolNames.WRITE || receipt.toolName == ToolNames.EDIT) ->
            listOfNotNull(json["localWorkspaceOutput"])
        else -> return emptyList()
    }
    return paths.mapNotNull { value ->
        val path = value.patchString() ?: return@mapNotNull null
        runCatching { relativePath(path) }.getOrNull()
    }.distinct()
}
