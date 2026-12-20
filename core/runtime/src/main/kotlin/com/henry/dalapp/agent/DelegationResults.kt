package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

private const val PREVIEW = 2_000
private fun String.excerpt(limit: Int) = take(limit).dropLastWhile { it.isHighSurrogate() }

/** The receipt id is the delivery key. This record never changes when another handoff arrives. */
fun delegationResultMessage(item: DelegationHandoff): AgentMessage {
    require(item.id.isNotBlank() && item.status.uppercase() in setOf("SUCCEEDED", "FAILED", "INTERRUPTED", "STOPPED"))
    val detail = item.detail.excerpt(PREVIEW)
    val payload = buildJsonObject {
        put("id", item.id)
        put("targetName", item.targetName)
        put("title", item.title)
        put("status", item.status.lowercase())
        put("detail", detail)
        if (detail != item.detail) put("truncated", true)
    }
    return AgentMessage(id = delegationResultId(item.id), role = MessageRole.NOTICE,
        content = payload.toString())
}

/** A continuation starts its own turn. Reference earlier results, never inline another copy. */
fun delegationContinuationMessage(ids: List<String>, original: AgentMessage): AgentMessage {
    require(original.role == MessageRole.USER && original.delegationSource == null)
    require(ids.isNotEmpty() && ids.distinct().size == ids.size)
    val context = buildJsonObject {
        put("ids", JsonArray(ids.map { JsonPrimitive(it) }))
        put("questionId", original.id)
        put("originalRequest", original.content.excerpt(4096))
    }
    return AgentMessage(id = delegationResumeId(UUID.randomUUID().toString()), role = MessageRole.NOTICE,
        content = context.toString())
}

/** A backup can carry completed records, never authority to start a run. */
fun AgentMessage.validDelegationBoundary(questions: Map<String, AgentMessage>): Boolean {
    if (role != MessageRole.NOTICE || !isDelegationResume) return false
    val fields = try { AgentJson.parseToJsonElement(content) as? JsonObject }
        catch (_: IllegalArgumentException) { null } ?: return false
    val ids = fields["ids"] as? JsonArray ?: return false
    if (ids.isEmpty() || ids.any { it !is JsonPrimitive || !it.isString || it.content.isBlank() }) return false
    if (fields.size == 1) return true // Original question was explicitly deleted.
    val question = questions[(fields["questionId"] as? JsonPrimitive)?.content ?: return false] ?: return false
    return fields.size == 3 && fields["originalRequest"] == JsonPrimitive(question.content.excerpt(4096))
}
