package com.henry.dalapp.ui.screens

import com.henry.dalapp.agent.ChatPreview
import com.henry.dalapp.agent.PreviewKind
import com.henry.dalapp.feature.chat.AssistantActivity
import com.henry.dalapp.feature.chat.GroupActivity
import com.henry.dalapp.feature.chat.SystemDestination
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostTaskReceipt
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.integration.SystemTarget
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.storage.ChatPreferences
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.InboxDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InboxTest {
    private val remote = HostedId("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002")
    private val device = HostDevice("ssh", "Device", remote.server, paired = true, grants = emptyMap(),
        user = null, assistants = emptyList(), online = true)
    private val owner = SystemTarget("phone", "Assistant", "Phone")
    private val group = SystemTarget("group:team", "Team", "Group")

    private fun head(id: String, incoming: Int, lastIncomingId: String?, at: Long = 10) =
        ChatPreview(id, at, id, PreviewKind.TEXT, incoming, lastIncomingId = lastIncomingId)

    @Test fun aLateRosterCanConfirmOnlyTheMeasuredOwnerAndCannotDropANewerReport() {
        val reports = InboxReadReports()
        val observed = ChatPreferences(seenIncoming = 1, seenId = "earlier")
        reports.saw(remote.key, "reply", observed)
        val first = reports.snapshot().getValue(remote.key)
        assertNull(reports.snapshot()[owner.id])
        val old = head("earlier", 1, "earlier")
        assertEquals(observed, observed.readMeasured(observed, old, first.id))
        val caughtUp = head("reply", 2, "reply")
        assertEquals("reply", observed.readMeasured(observed, caughtUp, first.id).seenId)
        reports.saw(remote.key, "next", observed)
        reports.acknowledge(remote.key, first)
        val next = reports.snapshot().getValue(remote.key)
        assertEquals("next", next.id)
        reports.acknowledge(remote.key, next)
        assertTrue(reports.snapshot().isEmpty())
    }

    @Test fun explicitUnreadOutlivesLateMeasurementUntilAFreshViewOfTheSameMessage() {
        val reports = InboxReadReports()
        val seen = ChatPreferences(seenIncoming = 1, seenId = "first")
        reports.saw(owner.id, "second", seen)
        val stale = reports.snapshot().getValue(owner.id)
        reports.invalidate(owner.id)
        val unread = seen.copy(markedUnread = true)
        val latest = head("second", 2, "second")
        assertEquals(unread, unread.readMeasured(stale.cursor, latest, stale.id))
        assertTrue(reports.snapshot().isEmpty())
        reports.saw(owner.id, latest.id, unread)
        reports.acknowledge(owner.id, stale)
        val fresh = reports.snapshot().getValue(owner.id)
        assertEquals(unread.readThrough(latest), unread.readMeasured(fresh.cursor, latest, fresh.id))
    }

    @Test fun viewportMustMatchCanonicalHeadAndCannotOverwriteAChangedCursor() {
        val first = head("reply", 1, "reply")
        val last = head("sent-after-reply", 1, "reply")
        val observed = ChatPreferences(seenIncoming = 0, markedUnread = true)
        assertEquals(observed, observed.readMeasured(observed, last, first.id))
        assertEquals(observed, observed.readMeasured(observed, null, "empty"))
        val read = observed.copy(pinned = true).readMeasured(observed, last, last.id)
        assertEquals(ChatPreferences(pinned = true, seenIncoming = 1, seenId = "reply"), read)
        assertEquals(read, read.readMeasured(observed, first, first.id))
        val restored = ChatPreferences()
        assertEquals(restored, restored.readMeasured(observed, last, last.id))
    }

    @Test fun seededHistoryStartsReadButNewIncomingAndManualUnreadRemainIndependent() {
        val historical = head("reply", 4, "reply")
        val old = InboxRow(owner, historical, ChatPreferences())
        assertEquals(0, old.unread)
        val seeded = old.copy(prefs = old.prefs.readThrough(historical))
        assertEquals(0, seeded.unread)
        assertEquals(0, seeded.copy(preview = head("sent", 4, "reply")).unread)
        assertEquals(2, seeded.copy(preview = head("sent", 6, "new-reply")).unread)
        assertEquals(1, seeded.copy(preview = head("replacement", 4, "replacement")).unread)
        val manual = seeded.copy(prefs = seeded.prefs.copy(markedUnread = true, muted = true))
        assertEquals(1, manual.unread)
        assertEquals(0, manual.badge)
    }

    @Test fun deletingTheLastReadReplyDoesNotTurnAnOlderOneIntoANewMessage() {
        val seen = ChatPreferences(seenIncoming = 2, seenId = "deleted")
        val previous = head("earlier", 1, "earlier")
        assertEquals(0, InboxRow(owner, previous, seen).unread)
        val rebased = seen.reconcileInboxHead(seen, previous)
        assertEquals(seen.copy(seenIncoming = 1, seenId = "earlier"), rebased)
        assertEquals(1, InboxRow(owner, head("new", 2, "new"), rebased).unread)
    }

    @Test fun historyChangesOnlyResetHistoryPreferencesAndRespectAConcurrentEdit() {
        val read = ChatPreferences(pinned = true, muted = true, markedUnread = true,
            seenIncoming = 6, seenId = "last-incoming", hiddenUntilId = "last-incoming")
        val fewer = head("last-incoming", 3, "last-incoming")
        val rebased = read.reconcileInboxHead(read, fewer)
        assertEquals(read.copy(seenIncoming = 3), rebased)
        val afterNew = InboxRow(owner, head("next", 4, "next"), rebased)
        assertEquals(1, afterNew.unread)
        assertEquals(ChatPreferences(pinned = true, muted = true, seenIncoming = 0), read.reconcileInboxHead(read, null))
        val outgoingOnly = ChatPreferences(seenIncoming = 0, markedUnread = true)
        assertEquals(ChatPreferences(seenIncoming = 0), outgoingOnly.reconcileInboxHead(outgoingOnly, null))
        val newlyRead = read.readThrough(head("next", 7, "next")).copy(hiddenUntilId = "next")
        assertEquals(newlyRead, newlyRead.reconcileInboxHead(read, null))
    }

    @Test fun hiddenRowsReturnForApprovalReconnectOrNewMessage() {
        val last = head("reply", 1, "reply")
        val hidden = InboxRow(group, last, ChatPreferences(hiddenUntilId = last.id))
        assertFalse(hidden.recent)
        assertTrue(hidden.copy(phase = GenerationPhase.APPROVAL).recent)
        assertTrue(hidden.copy(reconnect = true).recent)
        val arrived = hidden.copy(preview = head("next", 2, "next"))
        assertTrue(arrived.recent)
        assertNull(arrived.prefs.reconcileInboxHead(hidden.prefs, arrived.preview).hiddenUntilId)
        val initiallyEmpty = hidden.copy(preview = null, prefs = ChatPreferences(seenIncoming = 0))
        val removed = initiallyEmpty.copy(prefs = initiallyEmpty.prefs.copy(hiddenUntilId = initiallyEmpty.lastId))
        assertFalse(removed.recent)
        assertTrue(removed.copy(preview = last).recent)
    }

    @Test fun delegationApprovalFollowsTheExecutorAndGroupWorkDoesNotBecomePrivateApproval() {
        val delegation = AssistantActivity("run", "Review", GenerationPhase.APPROVAL, conversationId = owner.id,
            issuerId = "issuer")
        val assistant = HostAssistant(remote.assistant, "Executor", "model",
            active = HostRun("run", "APPROVAL", approvalId = "ask", issuer = "issuer"))
        assertEquals(GenerationPhase.APPROVAL, inboxPhase(SystemDestination.PHONE, local = delegation))
        assertEquals(GenerationPhase.APPROVAL, inboxPhase(SystemDestination.HOST, device = device, assistant = assistant))
        assertNull(inboxPhase(SystemDestination.HOST, device = device.copy(rosterConfirmed = false), assistant = assistant))
        val groupRun = assistant.copy(active = assistant.active?.copy(groupId = "team"))
        assertNull(inboxPhase(SystemDestination.HOST, device = device, assistant = groupRun))
        assertEquals(GenerationPhase.GENERATING, inboxPhase(SystemDestination.GROUP,
            group = GroupActivity(admitting = true, canReconnect = true)))
        assertNull(inboxPhase(SystemDestination.GROUP, group = GroupActivity(canReconnect = true)))
    }

    @Test fun absentPreferencesAreRemovedOnlyForConfirmedDeletionOrUnpair() {
        val deletedPhone = "deleted-phone"
        val deletedGroup = "group:deleted"
        val saved = setOf("self", owner.id, deletedPhone, deletedGroup, remote.key)
        val present = setOf(owner.id)
        for (unknown in listOf(device.copy(online = false), device.copy(connectionChecked = false),
            device.copy(rosterConfirmed = false), device.copy(outdated = true))) {
            assertEquals(setOf(deletedPhone, deletedGroup), expiredInboxPreferences(saved, present, listOf(unknown)))
        }
        val removed = setOf(deletedPhone, deletedGroup, remote.key)
        assertEquals(removed, expiredInboxPreferences(saved, present, listOf(device)))
        assertEquals(removed, expiredInboxPreferences(saved, present, listOf(device.copy(paired = false))))
        assertEquals(setOf(deletedPhone, deletedGroup), expiredInboxPreferences(saved, present, emptyList()))
        val cached = device.copy(paired = false, assistants = listOf(HostAssistant(remote.assistant, "Executor", "model")))
        assertEquals(setOf(deletedPhone, deletedGroup), expiredInboxPreferences(saved, present, listOf(cached)))
        assertEquals(setOf(deletedPhone, deletedGroup), expiredInboxPreferences(saved, present + remote.key, listOf(device)))
    }

    @Test fun orderingUsesPinThenMessageTimeNeverDraftOrTaskTime() {
        val empty = InboxRow(owner, null, ChatPreferences(), draft = InboxDraft("draft", false),
            hostedTask = HostTaskReceipt("run", "task", "Task", "SUCCEEDED", 900))
        val first = InboxRow(group, head("incoming", 1, "incoming", 3), ChatPreferences())
        val tied = first.copy(target = SystemTarget("group:other", "Other", "Group"))
        val pinned = empty.copy(target = SystemTarget("pin", "Pinned", "Phone"), prefs = ChatPreferences(pinned = true))
        assertEquals(listOf(pinned.key, tied.key, first.key, empty.key),
            listOf(empty, first, pinned, tied).sortedWith(inboxOrder).map { it.key })
        assertNull(empty.preview)
        assertTrue(empty.taskIsLatest)
    }
}
