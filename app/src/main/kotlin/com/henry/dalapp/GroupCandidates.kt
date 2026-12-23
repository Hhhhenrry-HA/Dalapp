package com.henry.dalapp

import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.feature.chat.GroupCandidate
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.HostDevice

/** Source identities follow the same routing as private chats. Keep cached offline rosters selectable. */
internal fun groupCandidates(
    phone: List<ConversationSummary>, hosts: Collection<HostDevice>, phoneLabel: String, phoneReady: Boolean,
): List<GroupCandidate> = buildList {
    for (assistant in phone.filter { it.isAssistant && com.henry.dalapp.storage.validPhoneAssistantId(it.id) }.sortedBy { it.title }) {
        add(GroupCandidate(GroupMember(assistant.id, assistant.title, phoneLabel), phoneReady, assistant.approvalMode == ApprovalMode.AUTO))
    }
    for (host in hosts.filter { it.paired && it.serverId.isNotBlank() }.sortedBy { it.name }) {
        for (assistant in host.assistants.sortedBy { it.name }) {
            add(GroupCandidate(GroupMember(HostedId(host.serverId, assistant.id).key, assistant.name, host.name),
                host.hasCurrentRoster, assistant.mode == ApprovalMode.AUTO))
        }
    }
}.distinctBy { it.member.id }
