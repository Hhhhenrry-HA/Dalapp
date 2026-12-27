package com.henry.dalapp.feature.extensions

import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.ServiceGrant
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.hostSkillDigest
import com.henry.dalapp.storage.hostSkillKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostedSkillsScopeTest {
    private val target = HostedId("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002")
    private val other = "00000000-0000-0000-0000-000000000003"
    private val skill = SkillDocument("review", "Review", "Review a project", "Read the diff.", updatedAt = 0)
    private val key = hostSkillKey(skill.id)
    private val synced = ServiceGrant(3, hostSkillDigest(skill), applied = 3)

    private fun host(id: String, extensions: Map<String, ServiceGrant>, online: Boolean = true) = HostDevice(
        sshId = id, name = "Same label", serverId = id, paired = true, grants = emptyMap(), user = null,
        assistants = emptyList(), online = online, extensions = extensions,
    )

    @Test fun confirmedDevicesShowDeliveryProgressAndLegacyDevicesWaitForConsent() {
        val hosts = listOf(host(other, mapOf(key to synced)), host(target.server, emptyMap()))
        assertEquals(HostedSkillStatus.WAITING_CONFIRMATION, hostedSkillScope(target, hosts, listOf(skill)).statuses[skill.id])
        assertEquals(HostedSkillStatus.SYNCED,
            hostedSkillScope(target.copy(server = other), hosts, listOf(skill)).statuses[skill.id])
        assertEquals(HostedSkillStatus.UNKNOWN, hostedSkillScope(target, hosts.take(1), listOf(skill)).statuses[skill.id])
        assertEquals(HostedSkillStatus.SYNCING, hostedSkillScope(target,
            listOf(hosts.last().copy(unified = true)), listOf(skill)).statuses[skill.id])
        assertNull(hostedSkillScope(target, hosts.take(1), listOf(skill)).device)
    }

    @Test fun staleOrUnconfirmedRevisionIsNotReportedAsApplied() {
        val original = host(target.server, mapOf(key to synced))
        val changed = skill.copy(body = "Check project rules first.")
        fun status(device: HostDevice, source: SkillDocument) = hostedSkillScope(target, listOf(device), listOf(source)).statuses[skill.id]
        assertEquals(HostedSkillStatus.SYNCING, status(original, changed))
        assertEquals(HostedSkillStatus.PENDING_OFFLINE, status(original.copy(online = false), changed))
        assertEquals(HostedSkillStatus.SYNCING, status(original.copy(extensions = mapOf(key to synced.copy(applied = 2))), skill))
        val disabled = skill.copy(enabled = false)
        assertEquals(HostedSkillStatus.REMOVING, status(original, disabled))
        assertEquals(HostedSkillStatus.DISABLED, status(original.copy(extensions = mapOf(key to ServiceGrant(4, null, 4))), disabled))
    }

    @Test fun pendingDeletionRemainsVisibleUntilConfirmed() {
        val extensions = mapOf(
            key to synced,
            hostSkillKey("waiting") to ServiceGrant(2, null, 1),
            hostSkillKey("removed") to ServiceGrant(2, null, 2),
            "mcp:review" to synced,
        )
        assertEquals(listOf("review", "waiting"), hostedSkillScope(target,
            listOf(host(target.server, extensions)), emptyList()).removing)
    }
}
