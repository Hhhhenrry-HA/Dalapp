package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.DeliveryPrelude
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.agent.WEB_FETCH_TOOL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Only the reading view groups consecutive steps. Each receipt still belongs to its own assistant batch. */
internal class ToolTimeline(history: List<AgentMessage>) {
    private val receipts = ToolReceipts(history)
    private val batches = mutableMapOf<String, MutableList<AgentMessage>>()
    private val anchors = mutableMapOf<String, String>()
    private val preludes = mutableMapOf<String, DeliveryPrelude>()
    private val deliveredBodies = mutableMapOf<String, String>()

    val rows = buildList {
        var group: String? = null
        var i = 0
        while (i < history.size) {
            val matchedPrelude = DeliverResponseProtocol.matchPreludeAt(history, i)
            if (matchedPrelude != null) {
                group = null
                val anchor = matchedPrelude.readAssistant
                preludes[anchor.id] = matchedPrelude
                add(anchor)
                for (id in matchedPrelude.ids) {
                    if (id != anchor.id) anchors[id] = anchor.id
                }
                i += matchedPrelude.messages.size
                continue
            }
            val message = history[i++]
            if (receipts.isAttached(message)) continue
            val delivered = DeliverResponseProtocol.deliveredBodyOrNull(message, receipts)
            if (delivered != null) deliveredBodies[message.id] = delivered
            val toolOnly = message.isToolOnly && delivered == null
            // A handoff may outlive this turn. Keep it anchored to its original batch instead
            // of rolling it into the surrounding generic tool steps or moving it as those stream.
            val hasHandoff = message.toolCalls.any { it.name == DELEGATE_TASK_TOOL }
            if (!toolOnly || hasHandoff) group = null
            val anchor = group ?: message.id
            if (group == null) add(message) else anchors[message.id] = anchor
            if (message.role == MessageRole.ASSISTANT && message.toolCalls.isNotEmpty()) {
                batches.getOrPut(anchor) { mutableListOf() }.add(message)
                if (toolOnly && !hasHandoff) group = anchor
            }
        }
    }

    fun anchor(id: String): String = anchors[id] ?: id

    fun prelude(row: AgentMessage): DeliveryPrelude? = preludes[row.id]

    fun deliveredBody(row: AgentMessage): String? = deliveredBodies[row.id]

    fun activity(row: AgentMessage, generating: Boolean, runningId: String?, waitingId: String?): ToolActivity? {
        if (row.role == MessageRole.TOOL) {
            // Unpaired historical result. Don't invent parameters or attach it to a nearby call.
            return ToolActivity(listOf(ToolStep(row, null, row, row.outcome())), rounds = 0)
        }
        val group = batches[row.id] ?: return null
        // One model turn can request multiple tools, and IDs may repeat in later turns.
        var roundsWithVisibleSteps = 0
        val steps = buildList {
            for (batch in group) {
                val live = generating && batch.id == receipts.latestBatchId
                var batchAdded = false
                for (call in batch.toolCalls) {
                    val receipt = receipts[batch.id][call.id]
                    if (DeliverResponseProtocol.deliveredBodyOrNull(call, receipt) != null) {
                        // Successful delivery is promoted out of tool steps as the main Markdown reply.
                        continue
                    }
                    val status = when {
                        receipt != null -> receipt.outcome()
                        batch.isStreaming -> ToolOutcomeStatus.PENDING
                        !live -> ToolOutcomeStatus.UNCONFIRMED
                        call.id == waitingId -> ToolOutcomeStatus.AWAITING_APPROVAL
                        call.id == runningId -> ToolOutcomeStatus.RUNNING
                        else -> ToolOutcomeStatus.PENDING
                    }
                    add(ToolStep(batch, call, receipt, status))
                    batchAdded = true
                }
                if (batchAdded) roundsWithVisibleSteps++
            }
        }
        if (steps.isEmpty()) return null
        return ToolActivity(rounds = roundsWithVisibleSteps, steps = steps)
    }
}

internal val AgentMessage.isToolOnly: Boolean get() = role == MessageRole.ASSISTANT && toolCalls.isNotEmpty() &&
    content.isBlank() && translation.isNullOrBlank() && attachments.isEmpty() && !isError

private fun AgentMessage.outcome() = when (toolStatus) {
    // Stored history cannot establish that an action is still running or waiting for consent.
    null, ToolOutcomeStatus.PENDING, ToolOutcomeStatus.RUNNING, ToolOutcomeStatus.AWAITING_APPROVAL ->
        if (isError) ToolOutcomeStatus.FAILED else ToolOutcomeStatus.UNCONFIRMED
    else -> toolStatus!!
}

internal data class ToolStep(
    val batch: AgentMessage,
    val call: ToolCall?,
    val receipt: AgentMessage?,
    val status: ToolOutcomeStatus,
) {
    val name get() = call?.name ?: receipt?.toolName.orEmpty()

    // A completed call can return both page evidence and failures. Do not change its execution status.
    fun partialWebFetch(): PartialWebFetch? {
        if (name != WEB_FETCH_TOOL || status != ToolOutcomeStatus.SUCCEEDED) return null
        val content = receipt?.content ?: return null
        val result = try {
            Json.parseToJsonElement(content) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        if (result["ok"] != JsonPrimitive(true)) return null
        val pages = result.objectCount("results") ?: return null
        val failures = result.objectCount("failures") ?: return null
        return PartialWebFetch(pages, failures)
    }
}

internal data class PartialWebFetch(val succeeded: Int, val failed: Int)

private fun JsonObject.objectCount(key: String): Int? =
    (this[key] as? JsonArray)?.takeIf { it.isNotEmpty() && it.all { item -> item is JsonObject } }?.size

internal class ToolActivity(val steps: List<ToolStep>, val rounds: Int) {
    // Wall time includes model turns between batches and time spent waiting for approval.
    val elapsedMs: Long? by lazy { duration() }

    private fun duration(): Long? {
        val start = steps.first().batch.createdAt
        if (start <= 0L) return null
        val end = steps.last().let { it.receipt?.createdAt ?: it.batch.createdAt }
        return (end - start).takeIf { it > 0L }
    }
}
