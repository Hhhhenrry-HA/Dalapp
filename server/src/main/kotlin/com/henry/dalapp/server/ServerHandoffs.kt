package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AssistantAvailability
import com.henry.dalapp.agent.AssistantConnection
import com.henry.dalapp.agent.AssistantWork
import com.henry.dalapp.agent.DELEGATE_TASK_TOOL
import com.henry.dalapp.agent.DelegationHandoff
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

/** A turn may delegate only to an idle assistant in this process. No phone addresses or credentials. */
internal class ServerHandoffs(
    private val sender: HostAssistant,
    private val lanes: Map<String, AssistantLane>,
    private val store: ServerStore,
    private val sharing: ServerSharing,
) {
    private data class Target(val assistant: HostAssistant, val grant: com.henry.dalapp.host.HostModelGrant?)
    private var pending: ServerReservation? = null

    fun tools() = delegationTools<Target>(
        owner = sender.id,
        assistants = { id ->
            val config = sharing.config
            val peers = if (id == null) lanes.values else listOfNotNull(lanes[id])
            peers.mapNotNull { it.view }.sortedBy { it.id }.map { peer ->
                val grant = config.grant(peer.modelId)
                val availability = AssistantAvailability.observed(AssistantWork.fromLiveRun(peer.active?.status),
                    AssistantConnection.LOCAL, grant != null)
                DelegationTarget(peer.id, peer.name, peer.mode, Target(peer, grant), availability)
            }
        },
        find = { store.handoff(sender.id, it) },
        accept = { item, target, task ->
            check(pending == null)
            pending = target.stamp.grant?.let { grant ->
                lanes[item.targetId]?.reserve(target.stamp.assistant, grant, item, sender.name, task)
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

private fun AgentMessage.receiptFields() = AgentJson.parseToJsonElement(content).jsonObject
private fun AgentMessage.fields(name: String) = receiptFields().getValue(name).jsonPrimitive.content
