package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.serialization.json.*

internal val EnvironmentKind.outputField: String? get() = when (this) {
    EnvironmentKind.LOCAL_WORKSPACE -> "localWorkspaceOutputs"
    EnvironmentKind.SERVER_WORKSPACE -> "serverWorkspaceOutputs"
    EnvironmentKind.SSH_REMOTE, EnvironmentKind.PROJECT_WORKSPACE -> null
}

data class WorkspaceOutput(val path: String, val digest: String? = null, val sizeBytes: Long? = null)

/** A display receipt for a remote private-chat reader. Retain byte verification and the file
 * name, not the host's directory layout or any other fields from the original tool result. */
fun WorkspaceOutput.displayReceipt(owner: EnvironmentKind): String {
    val name = path.substringAfterLast('/')
    return buildJsonObject {
        put("ok", true); put("scope", WORKSPACE_SCOPE); put("workspace", LOCAL_WORKSPACE_ID)
        put("path", name); put("digest", requireNotNull(digest)); put("sizeBytes", requireNotNull(sizeBytes))
        putJsonArray(requireNotNull(owner.outputField)) { add(name) }
    }.toString()
}

/** The owner is selected by the host, never by the text of a path. */
fun localWorkspaceOutputs(receipt: AgentMessage) = workspaceDeliveries(receipt, EnvironmentKind.LOCAL_WORKSPACE).map { it.path }
fun serverWorkspaceOutputs(receipt: AgentMessage) = workspaceDeliveries(receipt, EnvironmentKind.SERVER_WORKSPACE).map { it.path }

fun workspaceDeliveries(receipt: AgentMessage, owner: EnvironmentKind): List<WorkspaceOutput> {
    if (receipt.role != MessageRole.TOOL || receipt.isError || receipt.isStreaming || receipt.privateToTurn ||
        receipt.delegationSource != null || receipt.attachments.any { it.awaitingReview } ||
        receipt.toolStatus != ToolOutcomeStatus.SUCCEEDED ||
        receipt.toolName !in setOf(ToolNames.WRITE, ToolNames.APPLY_PATCH, ToolNames.MOVE, ToolNames.PRESENT)) return emptyList()
    val json = runCatching { Json.parseToJsonElement(receipt.content) as? JsonObject }.getOrNull() ?: return emptyList()
    if (json["ok"] != JsonPrimitive(true) || json["scope"] != JsonPrimitive(WORKSPACE_SCOPE)) return emptyList()
    if ("workspace" in json && json["workspace"] != JsonPrimitive(LOCAL_WORKSPACE_ID)) return emptyList()
    val paths = json[owner.outputField ?: return emptyList()] as? JsonArray ?: return emptyList()
    if (receipt.toolName == ToolNames.PRESENT) {
        if (json["workspace"] != JsonPrimitive(LOCAL_WORKSPACE_ID)) return emptyList()
        val path = paths.singleOrNull().patchString() ?: return emptyList()
        val digest = json["digest"].patchString() ?: return emptyList()
        val bytes = (json["sizeBytes"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return emptyList()
        if (json["path"].patchString() != path || com.henry.dalapp.model.WorkspacePath.deliverySegments(path) == null ||
            bytes !in 1..com.henry.dalapp.model.WorkspacePath.MAX_DELIVERY_BYTES || digest.length != 44 ||
            runCatching { java.util.Base64.getDecoder().decode(digest).size }.getOrNull() != 32) return emptyList()
        return listOf(WorkspaceOutput(path, digest, bytes))
    }
    return paths.mapNotNull { value ->
        val path = value.patchString() ?: return@mapNotNull null
        runCatching { WorkspaceOutput(relativePath(path)) }.getOrNull()
    }.distinct()
}
