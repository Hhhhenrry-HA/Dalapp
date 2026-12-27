package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AssistantAvailability
import com.henry.dalapp.agent.AssistantConnection
import com.henry.dalapp.agent.AssistantWork
import com.henry.dalapp.agent.DELEGATE_TASK_TOOL
import com.henry.dalapp.agent.DelegationDevice
import com.henry.dalapp.agent.DelegationHandoff
import com.henry.dalapp.agent.DelegationSource
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.generatedHandoffImages
import com.henry.dalapp.host.HostHandoffRef
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.isHandoffImage
import java.sql.Connection
import com.henry.dalapp.agent.DelegationTarget
import com.henry.dalapp.agent.MAX_DELEGATION_DETAIL
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.RESUME_ON_COMPLETION
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.delegationTools
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRun
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class ServerReservation(
    val item: DelegationHandoff,
    val release: () -> Unit,
    val dispatch: () -> HostReply,
)

/** A turn may delegate to an idle assistant in this process, or to one a family delegation link offers.
 * No phone addresses or credentials. */
internal class ServerHandoffs(
    private val sender: HostAssistant,
    private val lanes: Map<String, AssistantLane>,
    private val store: ServerStore,
    private val sharing: ServerSharing,
    private val links: ServerFamilyLinks,
) {
    private sealed interface Target
    private data class Local(val assistant: HostAssistant, val grant: com.henry.dalapp.host.HostModelGrant?) : Target
    private data class Remote(val target: RemoteTarget) : Target
    private var pending: ServerReservation? = null

    fun tools() = delegationTools<Target>(
        owner = sender.id,
        assistants = { id ->
            val config = sharing.config
            val peers = if (id == null) lanes.values else listOfNotNull(lanes[id])
            val local = peers.mapNotNull { it.view }.sortedBy { it.id }.map { peer ->
                val grant = config.grant(peer.modelId)
                val availability = AssistantAvailability.observed(AssistantWork.fromLiveRun(peer.active?.status),
                    AssistantConnection.LOCAL, grant != null)
                DelegationTarget<Target>(peer.id, peer.name, peer.mode, Local(peer, grant), availability)
            }
            // An id that is not unique across this host and its links is never offered.
            val remote = if (id != null && id in lanes) emptyList<DelegationTarget<Target>>() else links.targets()
                .groupBy { it.target.id }.values.mapNotNull { it.singleOrNull() }
                .filter { it.target.id !in lanes && (id == null || it.target.id == id) }
                .sortedBy { it.target.id }.map { item ->
                    DelegationTarget<Target>(item.target.id, "${item.target.name}（${item.link.link.name}）",
                        item.target.mode, Remote(item), item.availability)
                }
            local + remote
        },
        find = { store.handoff(sender.id, it) },
        linkedHosts = true,
        accept = { item, target, task ->
            check(pending == null)
            pending = when (val stamp = target.stamp) {
                is Local -> stamp.grant?.let { grant ->
                    lanes[item.targetId]?.reserve(stamp.assistant, grant, item, sender.name, task)
                }
                // The target admits or refuses after the receipt commits; a refusal comes back as the result.
                is Remote -> ServerReservation(item, release = {}) {
                    links.dispatch(sender.id, sender.name, item, stamp.target.link, task)
                }
            }
            pending != null
        },
    )

    fun match(message: AgentMessage): ServerReservation? = pending?.also {
        check(message.role == MessageRole.TOOL && message.toolName == DELEGATE_TASK_TOOL &&
            message.toolStatus == ToolOutcomeStatus.SUCCEEDED && message.fields("id") == it.item.id)
    }

    fun release() {
        val reserved = pending ?: return
        pending = null
        reserved.release()
    }
}

/** The issuing assistant's committed receipt is the capability. Missing peers/runs are never redispatched. */
internal fun ServerStore.handoff(owner: String, id: String): DelegationHandoff? {
    if (!validUuid(id)) return null
    val receipt = handoffReceipt(owner, id) ?: return null
    val target = receipt.fields("targetId")
    return receipt.peerResult(owner, id, handoffState(owner, target, id))
}

internal fun AgentMessage.peerResult(owner: String, id: String, state: HostRun?): DelegationHandoff {
    val fields = receiptFields()
    return DelegationHandoff(id, owner, fields.getValue("targetId").jsonPrimitive.content,
        fields.getValue("targetName").jsonPrimitive.content, fields.getValue("title").jsonPrimitive.content,
        state?.status ?: ServerEngine.INTERRUPTED, state?.detail?.take(MAX_DELEGATION_DETAIL) ?: ServerEngine.INTERRUPTED_DETAIL,
        resumeOnCompletion = fields[RESUME_ON_COMPLETION]?.jsonPrimitive?.booleanOrNull == true)
}

internal val DelegationHandoff.terminal: Boolean get() = when (status) {
    ServerEngine.SUCCEEDED, ServerEngine.FAILED, ServerEngine.STOPPED, ServerEngine.INTERRUPTED -> true
    else -> false
}

private data class HandoffAdmission(
    val run: HostRun, val active: Boolean, val source: DelegationSource, val peerReceipt: String?,
) {
    fun matches(lane: String, ref: HostHandoffRef): Boolean = when (source.device) {
        DelegationDevice.PHONE -> lane == ref.targetId && source.assistantId == ref.phoneOwnerId &&
            source.imageReceiptDigest == ref.digest
        DelegationDevice.SERVER -> lane == source.assistantId && ref.phoneOwnerId == null && peerReceipt == ref.receiptId
        // A linked host reads its own run only through the link's signed status request.
        DelegationDevice.HOST -> false
    }
}

/** The first question is immutable. Only a peer reservation can set runs.sender, never a phone request. */
private fun Connection.handoffAdmission(target: String, id: String): HandoffAdmission? = query(
    """SELECT r.state,r.active,q.body,r.sender,m.body FROM runs r
        JOIN messages q ON q.owner=r.owner AND q.id=r.question AND q.journal=r.id
        LEFT JOIN messages m ON m.owner=r.sender AND m.handoff=r.id AND m.journal=''
        WHERE r.owner=? AND r.id=?""", target, id,
) { row ->
    val run = HostWire.json.decodeFromString<HostRun>(row.getString(1))
    val question = HostWire.json.decodeFromString<AgentMessage>(row.getString(3))
    val source = question.delegationSource ?: return@query null
    if (question.role != MessageRole.USER || source.delegationId != id || run.id != id || run.issuer.isBlank() ||
        run.issuer != source.assistantName || run.taskId.isNotEmpty() || run.isGroup) return@query null
    val sender = row.getString(4)
    val receiptId = when (source.device) {
        DelegationDevice.PHONE -> {
            if (sender != null || !validUuid(source.assistantId) || source.imageReceiptDigest == null) return@query null
            null
        }
        DelegationDevice.SERVER -> {
            if (sender != source.assistantId || sender == target) return@query null
            val receipt = HostWire.json.decodeFromString<AgentMessage>(row.getString(5) ?: return@query null)
            if (!receipt.isHandoffReceipt(id, target)) return@query null
            receipt.id
        }
        DelegationDevice.HOST -> return@query null
    }
    HandoffAdmission(run, row.getInt(2) != 0, source, receiptId)
}.singleOrNull()

private fun AgentMessage.isHandoffReceipt(run: String, target: String): Boolean {
    if (!validUuid(id) || role != MessageRole.TOOL || toolName != DELEGATE_TASK_TOOL ||
        toolStatus != ToolOutcomeStatus.SUCCEEDED || isStreaming || isError) return false
    val fields = receiptFields()
    return fields["ok"]?.jsonPrimitive?.booleanOrNull == true && fields["id"]?.jsonPrimitive?.content == run &&
        fields["targetId"]?.jsonPrimitive?.content == target
}

internal fun ServerStore.canReturnHandoffImages(target: String, run: HostRun): Boolean = readHistory {
    handoffAdmission(target, run.id)?.let { it.active && it.run.issuer == run.issuer } == true
}

/** A run ID alone can retrieve an issuer's own text result, never bytes or media descriptors. */
internal fun ServerStore.handoffReply(lane: String, request: HostRequest): HostReply = synchronized(this) {
    val id = request.runId
    val ref = request.handoff
    val missing = ServerEngine.error("NOT_FOUND")
    if (!validUuid(id) || ref != null && (ref.runId != id || !validUuid(ref.receiptId) || !validUuid(ref.targetId))) return missing
    val result = if (ref?.phoneOwnerId != null) {
        val admitted = readHistory { handoffAdmission(lane, id) }?.takeIf { it.matches(lane, ref) } ?: return missing
        HostRun(id, admitted.run.status, admitted.run.detail.take(MAX_DELEGATION_DETAIL))
    } else {
        val item = handoff(lane, id) ?: return missing
        if (ref != null && (ref.targetId != item.targetId || handoffReceipt(lane, id)?.id != ref.receiptId)) return missing
        HostRun(id, item.status, item.detail)
    }
    val images = if (ref != null && result.status == ServerEngine.SUCCEEDED) readHistory {
        handoffImages(lane, ref)
    } else emptyList()
    HostReply(true, run = result, handoffImages = images)
}

/** No copied grant or recipient path survives either journal. Recheck the same scope for every block. */
internal fun Connection.handoffImages(lane: String, ref: HostHandoffRef): List<MessageAttachment> {
    if (!validUuid(ref.runId) || !validUuid(ref.targetId) || !validUuid(ref.receiptId)) return emptyList()
    val admission = handoffAdmission(ref.targetId, ref.runId) ?: return emptyList()
    if (admission.active || admission.run.status != ServerEngine.SUCCEEDED || !admission.matches(lane, ref)) return emptyList()
    val committed = query("""SELECT receipt,descriptor FROM generated_media
        WHERE owner=? AND run_id=? AND receipt IS NOT NULL""", ref.targetId, ref.runId) {
        it.getString(1) to it.getString(2)
    }.toHashSet()
    if (committed.isEmpty()) return emptyList()
    // Keep call pairing and the latest accepted plan, not the recipient's unbounded private tool output.
    val rows = query("""SELECT json_remove(body,'$.providerPayloadJson','$.thoughts') FROM messages
        WHERE owner=? AND journal=? AND (json_extract(body,'$.role') IN ('ASSISTANT','CHECKPOINT') OR
            json_extract(body,'$.toolName') IN (?,?)) ORDER BY seq""", ref.targetId, ref.runId,
        com.henry.dalapp.agent.TASK_PLAN_TOOL_NAME, com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME) {
        HostWire.json.decodeFromString<AgentMessage>(it.getString(1))
    }
    val products = rows.map { row -> row.copy(attachments = row.attachments.filter { (row.id to it.mediaDescriptor) in committed }) }
    return generatedHandoffImages(products).filter { it.isHandoffImage() }
}

private fun AgentMessage.receiptFields() = AgentJson.parseToJsonElement(content).jsonObject
private fun AgentMessage.fields(name: String) = receiptFields().getValue(name).jsonPrimitive.content
