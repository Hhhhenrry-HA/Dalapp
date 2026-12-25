package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** An unattended continuation is a new admission. A display rename changes the next prompt,
 * not the authority to continue. The host still checks the original receipts and live grants. */
data class ContinuationIdentity private constructor(
    private val profile: ResidentProfile,
    private val model: String,
    private val reasoning: ReasoningLevel,
    private val approval: ApprovalMode,
    private val summary: String?,
) {
    override fun toString() = "ContinuationIdentity(redacted)"

    companion object {
        fun of(profile: ResidentProfile, model: ModelPreset, approval: ApprovalMode, summary: ModelPreset?) =
            ContinuationIdentity(profile.copy(name = ""), model.id, model.reasoningLevel, approval, summary?.id)
    }
}

/** Derived from the current recipient's actual offer, never stored or accepted as a grant. */
enum class HandoffDrawing { NEW_IMAGES, NO_CHANNEL, NO_TOOLS, DENIED, NO_SERVICE }

private const val PREVIEW = 2_000

/** Only this turn's released image-generation receipts can contribute to a handoff. */
fun generatedHandoffImages(produced: List<AgentMessage>): List<MessageAttachment> {
    val turn = produced.subList(produced.indexOfLast { it.startsModelTurn } + 1, produced.size)
    if (turn.latestTaskPlan()?.let { it.needsReview || it.handedBack } == true) return emptyList()
    val receipts = ToolReceipts(turn)
    return turn.asSequence().filter { it.role == MessageRole.ASSISTANT && !it.isError && !it.isStreaming && !it.privateToTurn }
        .flatMap { batch -> batch.toolCalls.asSequence().filter { it.name == IMAGE_GENERATE_TOOL_NAME }
            .mapNotNull { receipts[batch.id][it.id] } }
        .filter { it.toolName == IMAGE_GENERATE_TOOL_NAME && it.isGeneratedProduct() }
        .filterNot { row -> row.attachments.any { it.awaitingReview } }
        .flatMap { it.attachments }.filter { it.kind == AttachmentKind.IMAGE }.distinctBy { it.id }.toList()
}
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
