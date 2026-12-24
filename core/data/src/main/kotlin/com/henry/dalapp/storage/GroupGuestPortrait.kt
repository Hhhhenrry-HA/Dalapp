package com.henry.dalapp.storage

import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.PortraitSubject
import com.henry.dalapp.agent.asGuest
import com.henry.dalapp.agent.SEND_EXPRESSION
import com.henry.dalapp.host.HostGuestPortrait
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostedId
import kotlinx.coroutines.flow.first

/** Read the named guest only after approval, from a single verified owning-device route. */
suspend fun DalappRepository.readGroupGuestPortrait(
    fleet: HostFleet, groupId: String, speakerId: String, guest: GroupMember,
): PortraitSubject {
    suspend fun checkMembers() {
        val members = checkNotNull(groups.get(groupId)).profile.members
        check(speakerId != guest.id && members.any { it.id == speakerId } && members.singleOrNull { it.id == guest.id } == guest)
    }
    checkMembers()
    val owner = HostedId.parse(guest.id)
    val subject = if (owner != null) fleet.readHostedGuest(owner, guest.name) else {
        val before = observePersona(guest.id).first()
        check(before.name == guest.name)
        before.expression.asGuest(guest.name) { readPortrait(guest.id, it) }.also {
            check(observePersona(guest.id).first() == before)
        }
    }
    checkMembers()
    return subject
}

/** Hold the same verified pairing across both reads and the single non-replayed approval write. */
suspend fun HostFleet.approveGroupGuests(
    speaker: HostedId, decision: HostRequest, reviewed: HostRun, load: suspend () -> List<HostGuestPortrait>?,
): Boolean = withHostedPersonaRoute(speaker) { send ->
    require(decision.action == "approve" && decision.approved && decision.serverId == speaker.server &&
        decision.assistantId == speaker.assistant && reviewed.groupId.isNotEmpty() && decision.groupId == reviewed.groupId &&
        decision.runId == reviewed.id && decision.approvalId.isNotEmpty() && decision.approvalId == reviewed.approvalId &&
        reviewed.approvalCall?.name == SEND_EXPRESSION)
    suspend fun verify() {
        val live = send(HostRequest("groupRun", runId = reviewed.id, groupId = reviewed.groupId)).run
        if (live == null || live.id != reviewed.id || live.groupId != reviewed.groupId || live.status != "APPROVAL" ||
            live.approvalId != reviewed.approvalId || live.approvalCall != reviewed.approvalCall || live.preview != reviewed.preview) {
            throw HostFailure("STALE")
        }
    }
    verify()
    val guests = load()
    verify()
    send(decision.copy(approved = guests != null, guestPortraits = guests.orEmpty()))
    guests != null
}
