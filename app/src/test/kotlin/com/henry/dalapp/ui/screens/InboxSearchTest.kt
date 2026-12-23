package com.henry.dalapp.ui.screens

import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.integration.SystemTarget
import com.henry.dalapp.storage.HostDevice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InboxSearchTest {
    private val remote = HostedId("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002")

    @Test fun deviceAndNameMatchesKeepDifferentChatKeys() {
        val phone = SystemTarget("phone-a", "Alex", "手机")
        val hosted = SystemTarget(remote.key, "Alex", "Lab")
        val group = SystemTarget("group:team", "Lab 群", "群聊")
        val targets = listOf(phone, hosted, group)
        assertEquals(listOf(phone.id, hosted.id), inboxMatchingTargets(targets, "alex").map { it.id })
        assertEquals(listOf(hosted.id, group.id), inboxMatchingTargets(targets, "LAB").map { it.id })
    }

    @Test fun groupResultKeepsPublicEventIdAndQualifiedOwner() = runBlocking {
        val profile = GroupProfile("Team", listOf(GroupMember("phone-a", "Alex", "手机")), "match")
        val profileEvent = GroupEvent(id = "profile", profile = profile, text = "match", createdAt = 0)
        val first = GroupThread("one", listOf(profileEvent, GroupEvent(id = "self", text = "match", createdAt = 1)))
        val second = GroupThread("two", listOf(profileEvent,
            GroupEvent(id = "reply", sender = profile.members.single(), text = "match", createdAt = 2)))
        val scoped = inboxGroupMatches(listOf(first, second), "group:two", "match").single()
        assertEquals("group:two", scoped.hit.conversationId)
        assertEquals("reply", scoped.hit.messageId)
        assertEquals(MessageRole.ASSISTANT.name, scoped.hit.role)
        assertEquals("Alex", scoped.sender)
        val all = inboxGroupMatches(listOf(first, second), null, "match").map { it.hit }
        assertEquals(listOf("reply", "self"), all.map { it.messageId })
        assertEquals(MessageRole.USER.name, all.last().role)
        assertEquals(emptyList<InboxSearchMatch>(), inboxGroupMatches(listOf(first, second), remote.key, "match"))
    }

    @Test fun remoteSearchRequiresCurrentPairedEndpointAndConfirmedExactAssistant() {
        val device = HostDevice(sshId = "ssh", name = "Lab", serverId = remote.server,
            paired = true, grants = emptyMap(), user = null, online = true,
            assistants = listOf(HostAssistant(remote.assistant, "Alex", "model")))
        assertEquals(device, inboxSearchHost(listOf(device), remote))
        val nonAdmitted = listOf(device.copy(paired = false), device.copy(online = false),
            device.copy(connectionChecked = false), device.copy(rosterConfirmed = false),
            device.copy(outdated = true), device.copy(assistants = emptyList()))
        nonAdmitted.forEach { assertNull(inboxSearchHost(listOf(it), remote)) }
        assertNull(inboxSearchHost(listOf(device, device.copy(sshId = "another")), remote))
    }
}
