package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.TaskPlanTool
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostToolActivity
import com.henry.dalapp.host.HostHistoryRequest
import com.henry.dalapp.host.HostWire

internal data class HostedMessage(val row: AgentMessage, val hasAttachments: Boolean) {
    companion object {
        fun from(row: AgentMessage) = HostedMessage(
            row.copy(attachments = row.attachments.filter { it.isHostedMedia }, providerPayloadJson = null),
            row.attachments.any { !it.isHostedMedia },
        )
    }
}

internal data class HostedChatHead(
    val assistant: HostAssistant,
    val draft: HostedMessage?,
    val changeToken: String,
    val toolActivity: HostToolActivity? = null,
    val plan: TaskPlanUiState? = null,
)

/** The cursor covers committed rows only. A draft can share its id with the next committed reply. */
internal data class HostedChatPages(
    val history: List<HostedMessage> = emptyList(),
    val first: Long = 0,
    val hasEarlier: Boolean = false,
    val hasLater: Boolean = false,
    val head: HostedChatHead? = null,
    val epoch: String = "",
    val replaceableQuestion: String? = null,
    val versionQuestions: Set<String> = emptySet(),
    val tail: String = "",
    val continuableQuestion: String? = null,
    val continuationVersion: String? = null,
    val candidateNotice: AgentMessage? = null,
    val draftQuestion: String? = null,
    val hasToolActivity: Boolean = false,
    // Only a complete snapshot sets the baseline. An empty chat starts at the empty id.
    private val initialFeedbackId: String? = null,
) {
    val last: Long get() = if (history.isEmpty()) 0 else first + (history.size - 1)

    val freshIssue: Boolean get() = latestFeedback?.let { it.isChatIssue() && initialFeedbackId != null && it.id != initialFeedbackId } == true

    val latestFeedback: AgentMessage? get() {
        if (hasLater || head == null || head.assistant.active != null) return null
        val lastRow = history.lastOrNull()?.row?.takeIf { it.id == tail } ?: return null
        return candidateNotice ?: lastRow
    }

    // The server validates recovery against its full history; a phone page may omit most of the tool batch.
    val continuationFeedbackId: String? get() {
        if (continuableQuestion == null || continuableQuestion != replaceableQuestion ||
            (continuationVersion != null) != (candidateNotice != null)) return null
        return latestFeedback?.takeIf { it.recovery != null }?.id
    }

    // The tracked run's detail is a fallback only. Keep it suppressed even after dismissing the canonical row.
    fun terminalIssueFallback(result: HostRun?): String? {
        if (result == null || result.status !in setOf("FAILED", "INTERRUPTED")) return null
        if (!result.compacting && candidateNotice?.isChatIssue() == true && latestFeedback?.id == candidateNotice.id) return null
        return result.detail.takeIf(String::isNotBlank)
    }

    // Keep the existing streaming text policy. A regeneration tool preview requires a live tail snapshot.
    fun visibleDraft(verified: Boolean): HostedMessage? {
        if (hasLater) return null
        val snapshot = head ?: return null
        val draft = snapshot.draft ?: return null
        if (draft.row.isStreaming) return draft
        val run = snapshot.assistant.active ?: return null
        return draft.takeIf { verified && (run.status == "RUNNING" || run.status == "APPROVAL") && draft.row.isToolOnly }
    }

    fun runningTools(run: HostRun?, verified: Boolean): ActiveToolCalls? {
        if (!verified || hasLater || run == null || run.status != "RUNNING") return null
        val snapshot = head ?: return null
        val activity = snapshot.toolActivity ?: return null
        if (run.id != snapshot.assistant.active?.id || run.id != activity.runId || activity.runningCallIds.isEmpty()) return null
        return ActiveToolCalls(activity.batchId, activity.runningCallIds)
    }

    fun retainsFailedRegeneration(request: HostRequest, result: HostRun): Boolean {
        val address = request.history ?: return false
        val replaces = request.action == com.henry.dalapp.host.HostHistoryActions.REGENERATE ||
            request.action == com.henry.dalapp.host.HostHistoryActions.RESUBMIT ||
            request.action == com.henry.dalapp.host.HostHistoryActions.CONTINUE && address.versionId.isNotEmpty()
        return replaces && request.runId == result.id &&
            result.status in setOf("FAILED", "INTERRUPTED") && !result.compacting &&
            !hasLater && head != null && head.assistant.active == null && address.epoch == epoch &&
            address.expectedTail.isNotEmpty() && address.expectedTail == tail && tail == history.lastOrNull()?.row?.id
    }

    fun visibleTaskPlan(run: HostRun?, verified: Boolean): TaskPlanUiState? {
        if (!verified || hasLater || run == null || !run.isPrivatePlanRun()) return null
        val snapshot = head ?: return null
        return snapshot.plan?.takeIf { it.runId == run.id && it.runId == snapshot.assistant.active?.id }
    }

    fun tailRequest(base: HostRequest, latest: Boolean, subscribe: Boolean): HostRequest = when {
        latest -> base
        subscribe -> base.copy(after = last, history = historyCursor(),
            changeToken = checkNotNull(head).changeToken, waitMillis = HostWire.MAX_WAIT_MILLIS)
        else -> base.copy(after = last, history = historyCursor())
    }

    private fun historyCursor() = epoch.takeIf { it.isNotEmpty() }?.let { HostHistoryRequest(epoch = it) }

    fun readEarlierRequest(base: HostRequest): HostRequest = base.copy(before = first, history = historyCursor())

    fun acceptLocated(reply: HostReply, assistantId: String, messageId: String): HostedChatPages {
        check(reply.messages.lastOrNull()?.id == messageId)
        val page = acceptTail(reply, assistantId, latest = true)
        return page.copy(head = HostedChatHead(reply.assistants.single(), null, reply.changeToken))
    }

    fun acceptTail(reply: HostReply, assistantId: String, latest: Boolean): HostedChatPages {
        reply.checkRange()
        val owner = reply.assistants.single { it.id == assistantId }
        if (!latest) {
            check(epoch == reply.history?.epoch.orEmpty())
            if (reply.messages.isNotEmpty()) check(reply.firstSequence == last + 1)
        }
        val page = reply.messages.map { HostedMessage.from(it) }
        val replaces = latest || history.isEmpty()
        val nextHead = if (reply.hasLater) head?.copy(plan = null) else HostedChatHead(
            owner, reply.draft?.let { HostedMessage.from(it) }, reply.changeToken.also { check(it.isNotEmpty()) },
            toolActivity = reply.toolActivity,
            plan = owner.active?.takeIf { it.isPrivatePlanRun() }?.let { run ->
                reply.planReceipt?.let(TaskPlanTool::fromReceipt)?.let { TaskPlanUiState(run.id, it) }
            },
        )
        return copy(
            history = if (replaces) page else if (page.isEmpty()) history else history + page,
            first = if (replaces) reply.firstSequence else first,
            hasEarlier = if (replaces) reply.hasEarlier else hasEarlier,
            hasLater = reply.hasLater,
            head = nextHead,
            epoch = reply.history?.epoch.orEmpty(),
            tail = reply.history?.tail.orEmpty(),
            replaceableQuestion = reply.history?.replaceableQuestion,
            continuableQuestion = reply.history?.continuableQuestion,
            continuationVersion = reply.history?.continuationVersion,
            candidateNotice = reply.history?.candidateNotice,
            draftQuestion = reply.history?.draftQuestion,
            hasToolActivity = reply.history?.hasToolActivity == true,
            initialFeedbackId = initialFeedbackId ?: if (reply.hasLater) null else {
                reply.history?.candidateNotice?.id ?: reply.history?.tail.orEmpty()
            },
            versionQuestions = (if (replaces) emptySet() else versionQuestions) + reply.history?.versionQuestions.orEmpty(),
        )
    }

    fun prepend(reply: HostReply): HostedChatPages {
        reply.checkRange()
        check(epoch == reply.history?.epoch.orEmpty())
        check(hasEarlier && reply.messages.isNotEmpty() && reply.lastSequence == first - 1)
        check(reply.assistants.single().id == head?.assistant?.id)
        return copy(history = reply.messages.map { HostedMessage.from(it) } + history,
            first = reply.firstSequence, hasEarlier = reply.hasEarlier,
            versionQuestions = versionQuestions + reply.history?.versionQuestions.orEmpty())
    }
}

private fun HostRun.isPrivatePlanRun() = !compacting && taskId.isEmpty() && groupId.isEmpty() && issuer.isEmpty() &&
    (status == "RUNNING" || status == "APPROVAL")

private fun HostReply.checkRange() {
    if (messages.isEmpty()) check(firstSequence == 0L && lastSequence == 0L && !hasLater)
    else check(firstSequence > 0 && lastSequence >= firstSequence && lastSequence - firstSequence == (messages.size - 1).toLong())
}

/** Only scan the tail committed since the reader's last verified cursor. */
internal fun hostedAutoRead(pages: HostedChatPages, previous: Long, owner: String,
                            legacyDelivery: (AgentMessage) -> String? = { null }): ChatWrittenReply? {
    if (pages.history.lastOrNull()?.row?.interruptsReply == true) return null
    val newRows = (pages.last - previous).coerceIn(0L, pages.history.size.toLong()).toInt()
    return pages.history.asReversed().take(newRows).firstNotNullOfOrNull { row ->
        row.row.writtenForSpeech(owner, legacyDelivery(row.row))
    }
}
