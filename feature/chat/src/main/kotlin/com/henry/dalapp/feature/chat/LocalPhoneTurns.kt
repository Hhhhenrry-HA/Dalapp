package com.henry.dalapp.feature.chat

import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.session.GenerationStopped
import com.henry.dalapp.storage.PhoneProgress
import com.henry.dalapp.storage.PhoneQuestion
import com.henry.dalapp.storage.PhoneTurns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext

/** Opt in only ordinary private-chat turns and approvals the desktop can present faithfully.
 * System UI, browser, task, profile and library actions stay on the phone. */
private val shareable = setOf(ToolNames.WRITE, ToolNames.MOVE, ToolNames.DELETE, ToolNames.APPLY_PATCH,
    ToolNames.EDIT_OFFICE, ToolNames.SHELL, ToolNames.PRESENT)

private fun ChatRun.view(client: String, decisions: Boolean, pending: PendingApproval?): HostRun {
    if (!ordinary || !committed.value) return HostRun("", "RUNNING")
    val id = origin?.takeIf { it.client == client }?.run ?: runId
    val review = pending?.takeIf { decisions && it.call.name in shareable &&
        it.call.argumentsJson.length <= 128 * 1024 && (it.preview?.toString()?.length ?: 0) <= 128 * 1024 }
    return HostRun(id, if (pending == null) "RUNNING" else "APPROVAL", approvalId = review?.id.orEmpty(),
        approvalCall = review?.call?.copy(providerId = null), preview = review?.preview?.toString().orEmpty())
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class LocalPhoneTurns(private val runs: StateFlow<Map<String, ChatRun>>,
                               private val start: suspend (PhoneQuestion) -> HostReply) : PhoneTurns {
    override fun live(owner: String, client: String, decisions: Boolean): Flow<PhoneProgress?> =
        runs.map { it[owner] }.distinctUntilChanged().flatMapLatest { turn ->
            if (turn == null) flowOf(null)
            else combine(turn.committed, turn.pending, turn.streaming) { _, approval, draft ->
                PhoneProgress(turn.view(client, decisions, approval), draft)
            }
        }

    override suspend fun send(question: PhoneQuestion) = withContext(Dispatchers.Main.immediate) { start(question) }

    override suspend fun control(client: String, request: HostRequest) = withContext(Dispatchers.Main.immediate) {
        val stale = HostReply(false, "STALE")
        val turn = runs.value[request.assistantId] ?: return@withContext stale
        val pending = turn.pending.value
        val visible = turn.view(client, true, pending)
        if (visible.id.isEmpty() || visible.id != request.runId) return@withContext stale
        when (request.action) {
            "stop" -> turn.job?.cancel(GenerationStopped()) ?: return@withContext stale
            "approve" -> {
                if (request.text.isNotEmpty() && (request.approved || pending?.call?.name == com.henry.dalapp.agent.SEND_EXPRESSION ||
                        !com.henry.dalapp.agent.ApprovalDecision.validNote(request.text))) {
                    return@withContext HostReply(false, "INVALID")
                }
                if (pending == null || visible.approvalId.isEmpty() || visible.approvalId != request.approvalId ||
                    !turn.resolveApproval(pending, request.approved, request.text)) return@withContext stale
            }
            else -> return@withContext HostReply(false, "FORBIDDEN")
        }
        HostReply(true, run = HostRun(visible.id, "RUNNING"))
    }
}
