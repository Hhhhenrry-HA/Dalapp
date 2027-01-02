package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.*

internal data class ChatLocation(val seq: Long, val revision: Long)

internal data class JournalLocation(val owner: String, val work: WireWorkHead?, val position: ChatLocation)

internal suspend fun AndroidResident.journalLocation(seq: Long) = read {
    val result = WireJournalLocation.read(command(Command.JournalLocation(seq)))
    JournalLocation(result.owner, result.work, ChatLocation(result.seq, result.revision))
}

internal val WireJournalHit.location get() = ChatLocation(seq, revision)

internal suspend fun AndroidResident.findMessages(
    query: String, after: WireJournalCursor?, owner: String? = null, thread: Long? = null, room: Long? = null,
) = read {
    WireJournalPage.read(command(Command.FindMessages(when {
        room != null -> WireJournalScope.Group(room)
        owner == null -> WireJournalScope.All
        thread == null -> WireJournalScope.Private(recipient(owner))
        else -> WireJournalScope.Work(recipient(owner), thread)
    }, query, after, 24)))
}