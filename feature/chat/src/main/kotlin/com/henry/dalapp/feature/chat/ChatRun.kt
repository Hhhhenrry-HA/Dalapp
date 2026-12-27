package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ActiveToolCalls
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.session.TaskAlerts
import com.henry.dalapp.storage.Delegation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.json.JsonObject

/** Only counts from the recipient's live plan may be shown on the issuer's card. */
data class DelegationProgress(val delegationId: String, val done: Int, val total: Int)

/** Safe to project in the drawer; no tool arguments, reply text or private notes. */
data class AssistantActivity(
    val runId: String,
    val topic: String,
    val phase: GenerationPhase,
    val fromName: String? = null,
    val scheduled: Boolean = false,
    val conversationId: String? = null,
    val issuerId: String? = null,
    val delegationProgress: DelegationProgress? = null,
) {
    val awaitingApproval get() = phase == GenerationPhase.APPROVAL
}

/** Each prompt has its own identity, even if the provider reuses the same tool-call ID. */
class PendingApproval internal constructor(val call: ToolCall, val preview: JsonObject?) {
    internal val decision = CompletableDeferred<com.henry.dalapp.agent.ApprovalDecision>()
    internal val id = java.util.UUID.randomUUID().toString()
    internal var rememberBrowserSite = false
}

/** Owned by one application job, not by the visible page. A scheduled turn has a separate
 * transcript, so its inbox and its assistant can both point to the same activity. */
internal class ChatRun(
    val id: String,
    title: String,
    val scheduled: ScheduledTurn? = null,
    val delegation: Delegation? = null,
    private val fromName: String? = null,
    val continuation: DelegationContinuation? = null,
    val effects: com.henry.dalapp.agent.TurnEffects = com.henry.dalapp.agent.TurnEffects(),
    val ordinary: Boolean = false,
    val origin: com.henry.dalapp.storage.PhoneOrigin? = null,
) {
    val committed = MutableStateFlow(origin == null)
    val delegatedEntry = delegation?.let { com.henry.dalapp.env.AssistantEntry.Delegated(it.receiptId.isNotBlank()) }
    val runId = scheduled?.runId ?: java.util.UUID.randomUUID().toString()
    val assistantId = if (scheduled == null) id else checkNotNull(scheduled.plan.spec.assistantId)
    var job: Job? = null
    var handoff: PendingHandoff? = null
    val awaitHandoffs = linkedSetOf<String>()
    var summaryPreset: ModelPreset? = null
    val streaming = MutableStateFlow<AgentMessage?>(null)
    val retry = MutableStateFlow<ChatRetry?>(null)
    val tools = MutableStateFlow<ActiveToolCalls?>(null)
    private val approval = MutableStateFlow<PendingApproval?>(null)
    val pending: kotlinx.coroutines.flow.StateFlow<PendingApproval?> get() = approval
    val awaitingApproval get() = approval.value != null

    suspend fun awaitApproval(call: ToolCall, preview: JsonObject?, alerts: TaskAlerts): com.henry.dalapp.agent.ApprovalDecision {
        currentCoroutineContext().ensureActive()
        check(approval.value == null)
        val request = PendingApproval(call, preview)
        val requestId = "$runId:${request.id}"
        // Withdraw on the decision itself, before the waiting coroutine resumes and updates storage.
        request.decision.invokeOnCompletion { alerts.localApprovalResolved(id, requestId) }
        return try {
            alerts.localApprovalRequested(id, requestId)
            approval.value = request
            val decision = request.decision.await()
            if (decision.approved && request.rememberBrowserSite) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    com.henry.dalapp.feature.chat.browser.rememberBrowserSite(assistantId, call, checkNotNull(preview))
                }
            }
            decision
        } finally {
            approval.compareAndSet(request, null)
            request.decision.cancel()
        }
    }

    /** [note] is the user's optional words with a decline; callers validate it with [com.henry.dalapp.agent.ApprovalDecision.validNote]. */
    fun resolveApproval(request: PendingApproval, approved: Boolean, note: String = ""): Boolean {
        val decision = com.henry.dalapp.agent.ApprovalDecision(approved, note)
        return approval.compareAndSet(request, null) && request.decision.complete(decision)
    }

    val compacting = MutableStateFlow(false)
    val preparing = MutableStateFlow(true)
    val plan = TaskPlanProjection(runId)
    private val topic = title.trim().lineSequence().firstOrNull().orEmpty().take(64)
    val activity = combine(approval, compacting, preparing, plan.state) { request, compressing, starting, progress ->
        val phase = when {
            request != null -> GenerationPhase.APPROVAL
            compressing -> GenerationPhase.COMPACTING
            starting -> GenerationPhase.PREPARING
            else -> GenerationPhase.GENERATING
        }
        val steps = progress?.plan?.steps.orEmpty()
        val counts = if (delegation != null && steps.isNotEmpty()) {
            DelegationProgress(delegation.id, steps.count { it.status == "completed" }, steps.size)
        } else null
        AssistantActivity(
            runId = runId, topic = steps.firstOrNull { it.status == "in_progress" }?.title ?: topic, phase = phase, fromName = fromName,
            scheduled = scheduled != null, conversationId = id, issuerId = delegation?.ownerId, delegationProgress = counts,
        )
    }
    val display = combine(
        combine(streaming, retry, ::Pair), tools, approval, combine(compacting, preparing, ::Pair), plan.state,
    ) { stream, tools, approval, flags, plan ->
        Display(this, stream.first.takeIf { delegation == null }, stream.second, tools, approval, flags.first, flags.second, plan)
    }

    data class Display(
        val run: ChatRun,
        val streamingMessage: AgentMessage?,
        val retry: ChatRetry?,
        val runningTools: ActiveToolCalls?,
        val pendingApproval: PendingApproval?,
        val isCompacting: Boolean,
        val saving: Boolean,
        val plan: TaskPlanUiState?,
    )
}
