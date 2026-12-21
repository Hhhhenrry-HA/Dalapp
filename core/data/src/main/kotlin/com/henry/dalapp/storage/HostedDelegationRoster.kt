package com.henry.dalapp.storage

import com.henry.dalapp.agent.AssistantAvailability
import com.henry.dalapp.agent.AssistantConnection
import com.henry.dalapp.agent.AssistantWork
import com.henry.dalapp.agent.DelegationTarget
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostedId

/** A successful empty roster is authoritative. A failed read can only supply cached identities. */
internal fun HostDevice.projectDelegationTargets(
    target: HostedId?, providerProfiles: List<ProviderProfile>, fresh: List<HostAssistant>?, failure: AssistantAvailability,
): List<DelegationTarget<ConversationSummary>> {
    val grants = models(providerProfiles).associate { it.id to it.grant }
    return (fresh ?: assistants).filter { target == null || it.id == target.assistant }.map { assistant ->
        val grant = grants[assistant.modelId]
        val summary = ConversationSummary(HostedId(serverId, assistant.id).key, "${assistant.name} · $name",
            assistant.modelId, ReasoningLevel.AUTO, assistant.mode, 0, 0, isAssistant = true,
            hostSshId = sshId, hostModelGrant = grant)
        val availability = if (fresh == null) failure else AssistantAvailability.observed(
            AssistantWork.fromLiveRun(assistant.active?.status), AssistantConnection.ONLINE, grant != null)
        DelegationTarget(summary.id, summary.title, summary.approvalMode, summary, availability)
    }
}
