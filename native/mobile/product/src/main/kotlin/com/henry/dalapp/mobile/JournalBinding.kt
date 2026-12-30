package com.henry.dalapp.mobile

import com.henry.dalapp.storage.WorkHead
import com.henry.dalapp.storage.workHead
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal data class ChatLocation(val seq: Long, val revision: Long)

internal data class JournalLocation(val owner: String, val work: WorkHead?, val position: ChatLocation)

internal suspend fun AndroidResident.journalLocation(seq: Long) = read {
    val result = command("journal_location") { put("seq", seq) }.jsonObject
    val work = result.getValue("work").takeUnless { it == JsonNull }?.jsonObject?.workHead()
    JournalLocation(result.string("owner"), work, ChatLocation(result.number("seq"), result.number("revision")))
}

@Serializable
internal data class JournalHit(
    val seq: Long,
    val revision: Long,
    val owner: String?,
    private val work: JsonObject?,
    val room: Long?,
    val run: Long?,
    val title: String,
    val sender: String?,
    val forwarded: Boolean,
    val at: Long,
    val text: String,
) {
    val location get() = ChatLocation(seq, revision)
    val thread: WorkHead? get() = work?.workHead()
}

@Serializable
internal data class JournalPage(val hits: List<JournalHit>, val next: JsonObject?)

internal suspend fun AndroidResident.findMessages(
    query: String, after: JsonObject?, owner: String? = null, thread: Long? = null, room: Long? = null,
) = read {
    Json.decodeFromJsonElement<JournalPage>(command("find_messages") {
        putJsonObject("scope") {
            put("kind", when {
                room != null -> "group"
                owner == null -> "all"
                thread == null -> "private"
                else -> "work"
            })
            owner?.let { put("target", target(it)) }
            thread?.let { put("thread", it) }
            room?.let { put("room", it) }
        }
        put("query", query)
        after?.let { put("after", it) }
        put("limit", 24)
    })
}
