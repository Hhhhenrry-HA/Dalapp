package com.henry.dalapp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

internal data class RemoteTaskNotice(val sessionId: String, val kind: TaskNoticeKind, val eventId: String)

internal sealed interface RemoteTaskNoticeChange {
    data class Post(val notice: RemoteTaskNotice) : RemoteTaskNoticeChange
    data class Dismiss(val notice: RemoteTaskNotice) : RemoteTaskNoticeChange
    /** A null session means the whole connection was lost, not that any request was answered. */
    data class Unobserved(val sessionId: String?) : RemoteTaskNoticeChange
}

/** The port supplies only identifiers and typed state. No request or transcript content crosses it. */
internal class RemoteTaskEvents {
    private val completed = mutableMapOf<String, Long>()
    private var hasBaseline = false

    fun receive(raw: String): List<RemoteTaskNoticeChange> {
        if (raw.length > 4_096) return emptyList()
        val packet = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyList()
        val type = packet.string("type")
        if (type == "disconnected") {
            hasBaseline = false
            completed.clear()
            return listOf(RemoteTaskNoticeChange.Unobserved(null))
        }
        if (type == "baseline") {
            hasBaseline = true
            completed.clear()
            return emptyList()
        }
        val session = packet.string("sessionId")?.takeIf(::validTaskId) ?: return emptyList()
        return when (type) {
            "baseline-record", "changed" -> {
                if (!hasBaseline) return emptyList()
                val turn = packet.number("turn") ?: return emptyList()
                val failed = (packet["failed"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: return emptyList()
                if (turn <= (completed[session] ?: 0L)) return emptyList()
                completed[session] = turn
                if (type == "baseline-record") return emptyList()
                val kind = if (failed) TaskNoticeKind.REMOTE_ERROR else TaskNoticeKind.REMOTE_ENDED
                listOf(RemoteTaskNoticeChange.Post(RemoteTaskNotice(session, kind, turn.toString())))
            }
            "unobserved" -> listOf(RemoteTaskNoticeChange.Unobserved(session))
            "pending" -> {
                val values = packet["pending"] as? JsonArray ?: return emptyList()
                val pending = values.map { value ->
                    (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return emptyList()
                }.toSet()
                listOf("approval" to TaskNoticeKind.APPROVAL, "question" to TaskNoticeKind.INPUT).map { (name, kind) ->
                    // observeState publishes current kinds only. Keep one slot per kind and session.
                    val notice = RemoteTaskNotice(session, kind, "current")
                    if (name in pending) RemoteTaskNoticeChange.Post(notice) else RemoteTaskNoticeChange.Dismiss(notice)
                }
            }
            else -> emptyList()
        }
    }
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
