package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.displayReceipt
import com.henry.dalapp.env.workspaceDeliveries
import com.henry.dalapp.host.*
import kotlinx.serialization.encodeToString
import java.sql.Connection

/** A usage client is not another configuration replica. Build the reply from allowed fields,
 * never by removing a few known secrets from the management response. */
internal fun ServerStore.clientRoster(request: HostRequest, grant: ClientGrant, lanes: Map<String, AssistantLane>,
    config: ServerConfig): HostReply {
    val previews = rosterRecords().first
    val roster = grant.assistants.mapNotNull { (id, rights) ->
        val owner = lanes[id]?.view ?: return@mapNotNull null
        owner.clientView(rights, roster = true).copy(preview = previews[id]?.takeIf { rights.files || it.kind == PreviewKind.TEXT })
    }.sortedBy { it.id }
    val scope = grant.assistants.filterKeys { id -> roster.any { it.id == id } }
    val usable = roster.filter { scope.getValue(it.id).canSend }.map { it.modelId }.toSet()
    val services = config.desktopView().let { view ->
        DesktopServices(view.models.filter { it.id in usable }.map { it.copy(provider = "") },
            view.compaction.takeIf { usable.isNotEmpty() }, null, emptyList(), 0, 0)
    }
    val token = contentDigest(HostWire.json.encodeToString(roster))
    return HostReply(true, assistants = if (token == request.changeToken) emptyList() else roster,
        changeToken = token, desktopServices = services, clientGrant = grant.copy(assistants = scope))
}

internal fun HostRun.allowsClientDecision() = isOrdinaryPrivateReply && status == ServerEngine.APPROVAL &&
    approvalCall != null && approvalCall?.name !in setOf(UpdateProfileTool.TOOL_NAME, SKILL_SAVE_TOOL_NAME)

private fun HostRun.clientView(rights: ClientRights, roster: Boolean = false): HostRun {
    // An unrelated task or group may occupy this lane. Its identity and controls are not shared.
    if (!isOrdinaryPrivateReply) return HostRun("", ServerEngine.RUNNING)
    val decision = !roster && rights.approve && allowsClientDecision()
    return HostRun(id, status, startedAt = startedAt, approvalId = if (decision) approvalId else "",
        preview = if (decision) preview else "", approvalCall = approvalCall?.takeIf { decision }?.copy(providerId = null))
}

private fun HostAssistant.clientView(rights: ClientRights, roster: Boolean = false) =
    HostAssistant(id, name, modelId.takeIf { rights.canSend }.orEmpty(), mode,
        active = active?.clientView(rights, roster), revision = revision)

internal fun ServerStore.clientReply(owner: String, reply: HostReply, rights: ClientRights): HostReply {
    if (!reply.ok) return ServerEngine.error(reply.error)
    val messages = if (reply.messages.isEmpty()) emptyList() else readHistory {
        reply.messages.map { row -> clientRow(owner, row, rights.files) }
    }
    return HostReply(true, assistants = reply.assistants.map { it.clientView(rights) }, messages = messages,
        firstSequence = reply.firstSequence, lastSequence = reply.lastSequence, hasEarlier = reply.hasEarlier,
        hasLater = reply.hasLater, changeToken = reply.changeToken, run = reply.run?.clientView(rights),
        history = reply.history?.let { HostHistoryReply(epoch = it.epoch, tail = it.tail) },
        draft = reply.draft?.takeIf { it.isStreaming && it.role == MessageRole.ASSISTANT && it.delegationSource == null }
            ?.let { AgentMessage(it.id, it.role, it.content, createdAt = it.createdAt, isStreaming = true) },
        file = reply.file.takeIf { rights.files }, upload = reply.upload.takeIf { rights.canUpload })
}

/** Preserve one position per committed row so that a hidden receipt never shifts the cursor.
 * Deliver Markdown at the successful receipt (even if the opening call was on a previous page). */
private fun Connection.clientRow(owner: String, row: AgentMessage, files: Boolean): AgentMessage {
    val hidden = AgentMessage(id = row.id, role = MessageRole.NOTICE, createdAt = row.createdAt)
    if (row.delegationSource != null || row.isDelegationEvent || row.privateToTurn || row.isStreaming) return hidden
    if (row.isError || row.requiresReview) return hidden.copy(isError = true, content = "这次回复未完成，请在管理手机上核对。")
    when (row.role) {
        MessageRole.USER -> return hidden.copy(role = row.role, content = row.content,
            attachments = if (files) row.attachments.map { it.copy(localPath = "", transcript = "") } else emptyList())
        MessageRole.ASSISTANT -> {
            val media = if (files) row.groupMedia().filter { it.isGroupMediaDescriptor() } else emptyList()
            val layout = row.expression?.takeIf { files && media.size == row.attachments.size && row.validExpression() }
            return hidden.copy(role = row.role, content = if (layout == null) row.writtenText() else row.content,
                attachments = media, expression = layout)
        }
        MessageRole.TOOL -> {
            if (row.toolStatus != ToolOutcomeStatus.SUCCEEDED) return hidden
            if (row.toolName == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL) {
                val call = receiptCall(owner, row) ?: return hidden
                val body = DeliverResponseProtocol.deliveredBodyOrNull(call, row) ?: return hidden
                return hidden.copy(role = MessageRole.ASSISTANT, content = body)
            }
            if (!files || privateChatToolProduct(row, EnvironmentKind.SERVER_WORKSPACE) == null || receiptCall(owner, row) == null) return hidden
            val visible = hidden.copy(role = MessageRole.TOOL, toolStatus = row.toolStatus, toolName = row.toolName)
            if (row.toolName != PRESENT_TOOL_NAME) return visible.copy(attachments = row.groupMedia().filter { it.isGroupMediaDescriptor() })
            val product = workspaceDeliveries(row, EnvironmentKind.SERVER_WORKSPACE).singleOrNull() ?: return hidden
            return visible.copy(content = product.displayReceipt(EnvironmentKind.SERVER_WORKSPACE))
        }
        MessageRole.NOTICE, MessageRole.CHECKPOINT -> return hidden
    }
}

/** Find the opening call in this specific batch, not by an id that a provider can reuse. */
private fun Connection.receiptCall(owner: String, row: AgentMessage): ToolCall? {
    val id = row.toolCallId ?: return null
    val batch = query("""SELECT b.seq, r.seq, b.body FROM messages r JOIN messages b
        ON b.owner=r.owner AND b.journal=r.journal AND b.seq<r.seq
        WHERE r.owner=? AND r.journal='' AND r.id=? AND r.handoff IS NULL
        AND json_extract(b.body,'$.role') IN ('USER','ASSISTANT','CHECKPOINT') ORDER BY b.seq DESC LIMIT 1""", owner, row.id) {
        Triple(it.getLong(1), it.getLong(2), HostWire.json.decodeFromString<AgentMessage>(it.getString(3)))
    }.singleOrNull() ?: return null
    val opener = batch.third
    if (opener.role != MessageRole.ASSISTANT || opener.isError || opener.isStreaming || opener.delegationSource != null) return null
    val call = opener.toolCalls.firstOrNull { it.id == id || it.wireId() == id }?.takeIf { it.name == row.toolName } ?: return null
    // Only the first receipt per exact call counts, just as in the original transcript.
    val previous = query("""SELECT id,json_extract(body,'$.toolCallId') FROM messages WHERE owner=? AND journal=''
        AND seq>? AND seq<? AND json_extract(body,'$.role')='TOOL' ORDER BY seq""", owner, batch.first, batch.second) {
        AgentMessage(it.getString(1), MessageRole.TOOL, toolCallId = it.getString(2), createdAt = 0)
    }
    return call.takeIf { ToolReceipts(listOf(opener) + previous + row).isAttached(row) }
}

/** Re-derive eligibility from the committed private journal for each chunk. A user upload,
 * scheduled attachment, previous write, unreviewed output or guessed path is not a delivery. */
internal fun ServerStore.clientDelivery(owner: String, request: HostFileRequest): Boolean = readHistory {
    val media = request.attachmentId
    val receipt = if (media != null) {
        query("SELECT receipt FROM generated_media WHERE owner=? AND id=?", owner, media) { it.getString(1) }.singleOrNull()
    } else request.receiptId.takeIf { request.index == 0 }
    if (receipt == null) return@readHistory false
    val row = query("SELECT body FROM messages WHERE owner=? AND journal='' AND id=? AND handoff IS NULL", owner, receipt) {
        HostWire.json.decodeFromString<AgentMessage>(it.getString(1)).forDisplay()
    }.singleOrNull() ?: return@readHistory false
    val visible = clientRow(owner, row, true)
    if (media == null) workspaceDeliveries(visible, EnvironmentKind.SERVER_WORKSPACE).size == 1
    else visible.groupMedia().any { it.id == media }
}
