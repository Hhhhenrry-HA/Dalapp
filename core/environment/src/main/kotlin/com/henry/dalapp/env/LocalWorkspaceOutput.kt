package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.File

fun localWorkspaceRoot(filesDir: File): File = File(filesDir, "workspace")

internal const val LOCAL_WORKSPACE_OUTPUT = "localWorkspaceOutput"

/** Only local mutation receipts advertise a workspace output. Older and SSH receipts omit it. */
fun localWorkspaceOutput(receipt: AgentMessage): String? {
    if (receipt.role != MessageRole.TOOL || receipt.isError || receipt.toolStatus != ToolOutcomeStatus.SUCCEEDED ||
        (receipt.toolName != ToolNames.WRITE && receipt.toolName != ToolNames.EDIT)) return null
    val json = runCatching { Json.parseToJsonElement(receipt.content) as? JsonObject }.getOrNull() ?: return null
    val ok = json["ok"] as? JsonPrimitive
    val output = json[LOCAL_WORKSPACE_OUTPUT] as? JsonPrimitive
    if (ok == null || ok.isString || ok.booleanOrNull != true || output == null || !output.isString) return null
    return output.contentOrNull?.takeIf { it.isNotBlank() }
}
