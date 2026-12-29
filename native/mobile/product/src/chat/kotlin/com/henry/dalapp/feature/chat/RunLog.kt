package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.*
import com.henry.dalapp.storage.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Existing Android effect adapters report events to the journal that admitted this run.
 * A work transcript never appears in the private reply/version tables. */
internal class RunLog(private val repo: DalappRepository, private val id: String, private val job: WorkThread?) {
    private val jobs get() = repo.jobs

    suspend fun context() = if (job == null) repo.getMessages(id)
        else jobs.read(job, context = true).map { it.message }

    suspend fun prelude(messages: List<AgentMessage>) {
        if (job == null) repo.appendPrelude(id, messages)
        else for (message in messages) jobs.record(job, message)
    }

    suspend fun compact(marker: AgentMessage, source: List<AgentMessage>) {
        if (job == null) repo.saveRunSummary(id, DalappRepository.PendingSummary(marker, source))
        else jobs.record(job, marker)
    }

    suspend fun draft(message: AgentMessage) {
        if (job == null) repo.checkpointReply(id, message)
        else jobs.record(job, message, draft = true)
    }

    suspend fun append(message: AgentMessage, handoff: Delegation? = null, reviewed: Set<String> = emptySet()) {
        if (job == null) check(repo.appendMessage(id, message, handoff, reviewed))
        else {
            check(handoff == null)
            jobs.record(job, message, reviewed)
        }
    }

    suspend fun commit(message: AgentMessage): Long? {
        if (job == null) return repo.commitReply(id, message)
        jobs.record(job, message)
        return null
    }

    suspend fun approval(waiting: Boolean) {
        if (job != null) jobs.signal(job, if (waiting) WorkSignal.APPROVAL else WorkSignal.RESUME)
    }

    suspend fun complete() {
        if (job == null) repo.completeRun(id)
        else jobs.signal(job, WorkSignal.SUCCESS)
    }

    suspend fun finish(partial: AgentMessage?, notice: AgentMessage?, stopped: Boolean = false) = withContext(NonCancellable) {
        if (job == null) repo.finishRun(id, partial, notice)
        else {
            if (partial != null && partial.content.isNotBlank()) {
                jobs.record(job, partial.copy(isStreaming = false, isError = true))
            }
            if (notice != null) jobs.record(job, notice)
            jobs.signal(job, when {
                notice?.requiresReview == true -> WorkSignal.INTERRUPTED
                stopped -> WorkSignal.STOPPED
                else -> WorkSignal.FAILURE
            })
        }
        Unit
    }
}
