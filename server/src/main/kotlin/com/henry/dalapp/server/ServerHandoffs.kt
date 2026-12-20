package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DELEGATE_TASK_TOOL
import com.henry.dalapp.agent.DelegationHandoff
import com.henry.dalapp.agent.DelegationTarget
import com.henry.dalapp.agent.MAX_DELEGATION_DETAIL
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.delegationTools
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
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
        assistants = { lanes.values.mapNotNull { it.view }.sortedBy { it.id }.map {
            DelegationTarget(it.id, it.name, it.mode, Target(it, sharing.config.grant(it.modelId)),
                it.commands.scope.name, it.commands.approval)
        } },
        busy = { id -> lanes[id]?.view?.let { it.active != null || sharing.config.grant(it.modelId) == null } ?: true },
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
    val fields = AgentJson.parseToJsonElement(receipt.content).jsonObject
    val target = fields.getValue("targetId").jsonPrimitive.content
    val state = handoffState(owner, target, id)
    return DelegationHandoff(id, owner, target, fields.getValue("targetName").jsonPrimitive.content,
        fields.getValue("title").jsonPrimitive.content,
        state?.status ?: ServerEngine.INTERRUPTED, state?.detail?.take(MAX_DELEGATION_DETAIL) ?: ServerEngine.INTERRUPTED_DETAIL)
}

private fun AgentMessage.fields(name: String) = AgentJson.parseToJsonElement(content).jsonObject.getValue(name).jsonPrimitive.content
