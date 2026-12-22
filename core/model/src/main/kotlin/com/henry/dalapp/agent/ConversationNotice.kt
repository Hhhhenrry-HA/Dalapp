package com.henry.dalapp.agent

import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A point-in-time observation attached to one assistant's question; never a read grant. */
@Serializable
data class ConversationNotice(val conversationId: String, val title: String, val spokenAt: Long) {
    internal fun modelText() = "$CONVERSATION_NOTICE_HEADER " + buildJsonObject {
        put("conversation_id", conversationId)
        put("title", title)
        put("spoken_at", Instant.ofEpochMilli(spokenAt).toString())
    } + "\nYou spoke in this conversation. If it is relevant to this turn, you can look up the history."
}

internal const val CONVERSATION_NOTICE_HEADER = "[Recent conversation activity]"
