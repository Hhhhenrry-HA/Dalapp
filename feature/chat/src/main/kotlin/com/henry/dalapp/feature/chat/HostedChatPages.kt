package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ActiveToolCalls
import com.henry.dalapp.host.interruptsReply
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostedChatPages

internal fun HostedChatPages.runningTools(run: HostRun?, verified: Boolean): ActiveToolCalls? =
    visibleToolActivity(run, verified)?.let { ActiveToolCalls(it.batchId, it.runningCallIds) }

internal fun HostedChatPages.visibleTaskPlan(run: HostRun?, verified: Boolean): TaskPlanUiState? =
    visiblePlan(run, verified)?.let { TaskPlanUiState(it.runId, it.plan) }

/** Only scan the tail committed since the reader's last verified cursor. */
internal fun hostedAutoRead(pages: HostedChatPages, previous: Long, owner: String,
                             legacyDelivery: (AgentMessage) -> String? = { null }): ChatWrittenReply? {
    if (pages.history.lastOrNull()?.row?.interruptsReply == true) return null
    val newRows = (pages.last - previous).coerceIn(0L, pages.history.size.toLong()).toInt()
    return pages.history.asReversed().take(newRows).firstNotNullOfOrNull { row ->
        row.row.writtenForSpeech(owner, legacyDelivery(row.row))
    }
}
