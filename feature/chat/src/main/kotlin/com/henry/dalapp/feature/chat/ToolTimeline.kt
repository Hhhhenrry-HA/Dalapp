package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolReceipts

/** Only the reading view groups consecutive steps. Each receipt still belongs to its own assistant batch. */
internal class ToolTimeline(history: List<AgentMessage>) {
    private val receipts = ToolReceipts(history)
    private val batches = mutableMapOf<String, MutableList<AgentMessage>>()
    private val anchors = mutableMapOf<String, String>()
    val rows = buildList {
        var group: String? = null
        for (message in history) {
            if (receipts.isAttached(message)) continue
            if (!message.isToolOnly) group = null
            val anchor = group ?: message.id
            if (group == null) add(message) else anchors[message.id] = anchor
            if (message.role == MessageRole.ASSISTANT && message.toolCalls.isNotEmpty()) {
                batches.getOrPut(anchor) { mutableListOf() }.add(message)
                if (message.isToolOnly) group = anchor
            }
        }
    }

    fun anchor(id: String): String = anchors[id] ?: id

    fun activity(row: AgentMessage, generating: Boolean, runningId: String?, waitingId: String?): ToolActivity? {
        if (row.role == MessageRole.TOOL) {
            // Unpaired historical result. Don't invent parameters or attach it to a nearby call.
            return ToolActivity(listOf(ToolStep(row, null, row, row.outcome())))
        }
        val group = batches[row.id] ?: return null
        return ToolActivity(group.flatMap { batch ->
            val live = generating && batch.id == receipts.latestBatchId
            batch.toolCalls.map { call ->
                val receipt = receipts[batch.id][call.id]
                val status = when {
                    receipt != null -> receipt.outcome()
                    batch.isStreaming -> ToolOutcomeStatus.PENDING
                    !live -> ToolOutcomeStatus.UNCONFIRMED
                    call.id == waitingId -> ToolOutcomeStatus.AWAITING_APPROVAL
                    call.id == runningId -> ToolOutcomeStatus.RUNNING
                    else -> ToolOutcomeStatus.PENDING
                }
                ToolStep(batch, call, receipt, status)
            }
        })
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
}

internal class ToolActivity(val steps: List<ToolStep>) {
    val current = steps.firstOrNull { it.status == ToolOutcomeStatus.AWAITING_APPROVAL || it.status == ToolOutcomeStatus.RUNNING }
        ?: steps.firstOrNull { it.status == ToolOutcomeStatus.PENDING }
    val issues = steps.filter { it.status == ToolOutcomeStatus.FAILED || it.status == ToolOutcomeStatus.SKIPPED ||
        it.status == ToolOutcomeStatus.STOPPED || it.status == ToolOutcomeStatus.UNCONFIRMED }
    val succeeded = steps.all { it.status == ToolOutcomeStatus.SUCCEEDED }

    // Wall time includes model turns between batches and time spent waiting for approval.
    val elapsedMs: Long? = if (current != null) null else duration()

    private fun duration(): Long? {
        val start = steps.first().batch.createdAt
        if (start <= 0L) return null
        var end = start
        for (step in steps) {
            val at = step.receipt?.createdAt ?: return null
            if (step.call == null || at < step.batch.createdAt || at < end) return null
            end = at
        }
        return (end - start).takeIf { it > 0L }
    }
}
