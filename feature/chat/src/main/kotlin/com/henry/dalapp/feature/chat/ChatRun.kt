package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.storage.Delegation
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

/** Only newly generated outputs are user-facing deliverables. Never forward reference or workspace images. */
internal fun generatedHandoffImages(produced: List<AgentMessage>): List<MessageAttachment> = produced
    .filter { it.role == MessageRole.TOOL && it.toolName == IMAGE_GENERATE_TOOL_NAME && it.toolStatus == ToolOutcomeStatus.SUCCEEDED }
    .flatMap { it.attachments }.filter { it.kind == AttachmentKind.IMAGE }.distinctBy { it.id }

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

/** Owned by one application job, not by the visible page. A scheduled turn has a separate
 * transcript, so its inbox and its assistant can both point to the same activity. */
internal class ChatRun(
    val id: String,
    title: String,
    val scheduled: ScheduledTurn? = null,
    val delegation: Delegation? = null,
    private val fromName: String? = null,
) {
    val runId = scheduled?.runId ?: java.util.UUID.randomUUID().toString()
    val assistantId = if (scheduled == null) id else scheduled.plan.spec.assistantId
    var job: Job? = null
    var handoff: PendingHandoff? = null
    val streaming = MutableStateFlow<AgentMessage?>(null)
    val retry = MutableStateFlow<ChatRetry?>(null)
    val tool = MutableStateFlow<ToolCall?>(null)
    val approval = MutableStateFlow<PendingApproval?>(null)
    val compacting = MutableStateFlow(false)
    val preparing = MutableStateFlow(true)
    val plan = TaskPlanProjection(id)
    private val topic = title.trim().lineSequence().firstOrNull().orEmpty().take(64)
    val activity = combine(approval, compacting, preparing, plan.state) { request, compressing, starting, progress ->
        val phase = when {
            request != null -> GenerationPhase.APPROVAL
            compressing -> GenerationPhase.COMPACTING
            starting -> GenerationPhase.PREPARING
            else -> GenerationPhase.GENERATING
        }
        val counts = if (delegation != null && progress != null && progress.steps.isNotEmpty()) {
            DelegationProgress(delegation.id, progress.done, progress.steps.size)
        } else null
        AssistantActivity(
            runId = runId, topic = progress?.current?.title ?: topic, phase = phase, fromName = fromName,
            scheduled = scheduled != null, conversationId = id, issuerId = delegation?.ownerId, delegationProgress = counts,
        )
    }
    val display = combine(
        combine(streaming, retry, ::Pair), tool, approval, combine(compacting, preparing, ::Pair), plan.state,
    ) { stream, tool, approval, flags, plan ->
        Display(this, stream.first, stream.second, tool, approval, flags.first, flags.second, plan)
    }

    data class Display(
        val run: ChatRun,
        val streamingMessage: AgentMessage?,
        val retry: ChatRetry?,
        val runningToolCall: ToolCall?,
        val pendingApproval: PendingApproval?,
        val isCompacting: Boolean,
        val saving: Boolean,
        val plan: TaskPlanUiState?,
    )
}
