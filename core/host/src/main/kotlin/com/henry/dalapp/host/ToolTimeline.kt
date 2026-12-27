package com.henry.dalapp.host

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DELEGATE_TASK_TOOL
import com.henry.dalapp.agent.isDelegationEvent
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

// Phone and desktop pair tool calls with receipts through this one projection.
val AgentMessage.interruptsReply: Boolean get() =
    role == MessageRole.NOTICE || role == MessageRole.CHECKPOINT && compaction?.applied != true

/** Only the reading view groups consecutive steps. Each receipt still belongs to its own assistant batch. */
private class CommittedTimeline(history: List<AgentMessage>, privateChat: Boolean) {
    val interrupted = history.lastOrNull()?.interruptsReply == true
    val receipts = ToolReceipts(history)
    val batches = mutableMapOf<String, MutableList<AgentMessage>>()
    val anchors = mutableMapOf<String, String>()
    val preludes = mutableMapOf<String, DeliveryPrelude>()
    val deliveredBodies = mutableMapOf<String, String>()
    val matchedToolResults = hashSetOf<String>()
    var trailingGroup: String? = null
        private set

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
            // Keep automatic follow-up boundaries in history, not as actionable-looking chat rows.
            if (message.role == MessageRole.NOTICE && (privateChat || message.isDelegationEvent) ||
                privateChat && message.role == MessageRole.CHECKPOINT && message.compaction?.applied != true) {
                group = null
                continue
            }
            if (receipts.isAttached(message)) continue
            val delivered = DeliverResponseProtocol.deliveredBodyOrNull(message, receipts)
            if (delivered != null) deliveredBodies[message.id] = delivered
            // A handoff may outlive the turn and must keep its own anchor.
            val grouped = delivered == null && message.groupsWithTools
            if (!grouped) group = null
            val anchor = group ?: message.id
            if (group == null) add(message) else anchors[message.id] = anchor
            if (message.role == MessageRole.ASSISTANT && message.toolCalls.isNotEmpty()) {
                batches.getOrPut(anchor) { mutableListOf() }.add(message)
                for (receipt in receipts[message.id].values) anchors[receipt.id] = anchor
                if (!message.isError && !message.isStreaming && message.delegationSource == null) {
                    for (call in message.toolCalls) {
                        val receipt = receipts[message.id][call.id]
                        if (receipt != null && receipt.toolName == call.name) matchedToolResults.add(receipt.id)
                    }
                }
                if (grouped) group = anchor
            }
        }
        trailingGroup = group
    }

    // The immutable prefix contributes the same List hash to every draft in this snapshot.
    val rowsHash by lazy { rows.hashCode() }
}

private val AgentMessage.groupsWithTools: Boolean get() =
    isToolOnly && toolCalls.none { it.name == DELEGATE_TASK_TOOL }

private class DraftRows(private val base: CommittedTimeline, private val draft: AgentMessage) :
    AbstractList<AgentMessage>(), RandomAccess {
    override val size get() = base.rows.size + 1
    override fun get(index: Int) = if (index == base.rows.size) draft else base.rows[index]
    override fun equals(other: Any?) = if (other is DraftRows && base === other.base) draft == other.draft
        else super.equals(other)
    override fun hashCode() = 31 * base.rowsHash + draft.hashCode()
}

/** Ephemeral call IDs are meaningful only in their originating assistant batch. */
data class ActiveToolCalls(val batchId: String, val callIds: Set<String>) {
    fun without(callId: String): ActiveToolCalls? =
        (callIds - callId).takeIf { it.isNotEmpty() }?.let { copy(callIds = it) }
}

/** A draft has no receipts. An isolated preview must not extend a committed tool group. */
class ToolTimeline private constructor(
    private val base: CommittedTimeline,
    private val draft: AgentMessage?,
    isolateDraft: Boolean = false,
) {
    constructor(history: List<AgentMessage>, privateChat: Boolean = false) :
        this(CommittedTimeline(history.map { it.forMediaDisplay() }, privateChat), null)

    val interrupted get() = base.interrupted

    fun withDraft(message: AgentMessage, isolated: Boolean = false) = ToolTimeline(base, message, isolated)

    // Each model step starts with an empty stream. Even a zero-height list item would add spacing.
    // An isolated draft owns a visible notice or a separate regeneration preview.
    private val draftAnchor = when {
        draft == null -> null
        isolateDraft -> draft.id
        draft.groupsWithTools -> base.trailingGroup ?: draft.id
        draft.isStreaming && draft.toolCalls.isEmpty() && draft.isAssistantWithoutBody ->
            if (draft.thoughts.isEmpty()) null else base.trailingGroup ?: draft.id
        else -> draft.id
    }
    val rows: List<AgentMessage> = if (draft != null && draftAnchor == draft.id) DraftRows(base, draft) else base.rows
    val hasStreamingDraft get() = draft?.isStreaming == true

    fun anchor(id: String): String = if (id == draft?.id) draftAnchor ?: id else base.anchors[id] ?: id

    // Until a call or reply arrives, show the next thought only inside the expanded group.
    // It is not a tool step and its text deltas must not rebuild the group's receipts.
    fun pendingThought(id: String): AgentMessage? = draft?.takeIf {
        draftAnchor == id && it.id != id && it.toolCalls.isEmpty()
    }

    private fun draftBatch(id: String) = draft?.takeIf { draftAnchor == id && it.toolCalls.isNotEmpty() }

    // A new stream ends the previous batch's live state, even before it has a row of its own.
    private val latestBatchId = when {
        draft == null -> base.receipts.latestBatchId
        draft.toolCalls.isEmpty() -> null
        else -> draft.id
    }
    val liveRowId = latestBatchId?.let(::anchor)
    fun activityKey(id: String): Any = if (draftBatch(id) != null) this else base

    fun prelude(row: AgentMessage): DeliveryPrelude? = base.preludes[row.id]

    fun deliveredBody(row: AgentMessage): String? = base.deliveredBodies[row.id]

    fun isMatchedToolResult(row: AgentMessage): Boolean = row.id in base.matchedToolResults

    fun activity(row: AgentMessage, generating: Boolean, running: ActiveToolCalls? = null, waitingId: String? = null): ToolActivity? {
        if (row.role == MessageRole.TOOL) {
            // Unpaired historical result. Don't invent parameters or attach it to a nearby call.
            return ToolActivity(listOf(ToolStep(row, null, row, row.outcome())), rounds = 0)
        }
        val group = base.batches[row.id]
        val extra = draftBatch(row.id)
        if (group == null && extra == null) return null
        // One model turn can request multiple tools, and IDs may repeat in later turns.
        var roundsWithVisibleSteps = 0
        val steps = buildList<ToolStep> {
            fun appendBatch(batch: AgentMessage) {
                val live = generating && batch.id == latestBatchId
                var batchAdded = false
                for (call in batch.toolCalls) {
                    val receipt = base.receipts[batch.id][call.id]
                    if (DeliverResponseProtocol.deliveredBodyOrNull(call, receipt) != null) {
                        // Successful delivery is promoted out of tool steps as the main Markdown reply.
                        continue
                    }
                    val status = when {
                        receipt != null -> receipt.outcome()
                        batch.isStreaming -> ToolOutcomeStatus.PENDING
                        !live -> ToolOutcomeStatus.UNCONFIRMED
                        call.wireId() == waitingId -> ToolOutcomeStatus.AWAITING_APPROVAL
                        running != null && running.batchId == batch.id && call.wireId() in running.callIds -> ToolOutcomeStatus.RUNNING
                        else -> ToolOutcomeStatus.PENDING
                    }
                    add(ToolStep(batch, call, receipt, status))
                    batchAdded = true
                }
                if (batchAdded) roundsWithVisibleSteps++
            }
            for (batch in group.orEmpty()) appendBatch(batch)
            if (extra != null) appendBatch(extra)
        }
        if (steps.isEmpty()) return null
        return ToolActivity(rounds = roundsWithVisibleSteps, steps = steps)
    }
}

private fun AgentMessage.outcome() = when (toolStatus) {
    // Stored history cannot establish that an action is still running or waiting for consent.
    null, ToolOutcomeStatus.PENDING, ToolOutcomeStatus.RUNNING, ToolOutcomeStatus.AWAITING_APPROVAL ->
        if (isError) ToolOutcomeStatus.FAILED else ToolOutcomeStatus.UNCONFIRMED
    else -> toolStatus!!
}

data class ToolStep(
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

    /** A command step whose live output a reader may follow: running now, or answered while its command kept running. */
    fun followsCommand(): Boolean {
        if (name != com.henry.dalapp.env.ToolNames.SHELL && name != com.henry.dalapp.env.SHELL_OUTPUT) return false
        val content = receipt?.content ?: return status == ToolOutcomeStatus.RUNNING
        val result = try { Json.parseToJsonElement(content) as? JsonObject } catch (_: IllegalArgumentException) { null }
        return result?.get("state") == JsonPrimitive("running")
    }
}

data class PartialWebFetch(val succeeded: Int, val failed: Int)

private fun JsonObject.objectCount(key: String): Int? =
    (this[key] as? JsonArray)?.takeIf { it.isNotEmpty() && it.all { item -> item is JsonObject } }?.size

class ToolActivity(val steps: List<ToolStep>, val rounds: Int) {
    val hostedMedia by lazy {
        steps.flatMap { it.receipt?.attachments.orEmpty() }.filter { it.hostedAttachmentExtension() != null }.distinctBy { it.id }
    }

    // Wall time includes model turns between batches and time spent waiting for approval.
    val elapsedMs: Long? by lazy { duration() }

    private fun duration(): Long? {
        val start = steps.first().batch.createdAt
        if (start <= 0L) return null
        // A partial batch cannot establish its wall time, and input order is not completion order.
        if (steps.any { it.receipt == null }) return null
        val end = steps.maxOf { checkNotNull(it.receipt).createdAt }
        return (end - start).takeIf { it > 0L }
    }
}
