package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.latestTaskPlan
import com.henry.dalapp.tasks.REPORT_TASK
import com.henry.dalapp.tasks.ScheduledExecution
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskResult

/** The phone owns the validated occurrence history and the decision to yield a worker window. */
internal class ScheduledTurn(
    val plan: ScheduledTask,
    val runId: String,
    preset: ModelPreset,
    val history: List<AgentMessage> = listOf(AgentMessage(role = MessageRole.USER, content = plan.spec.instruction)),
    private val windowEnding: () -> Boolean = { false },
) {
    private val execution = ScheduledExecution(plan.spec, plan.baseline, preset)
    val report get() = execution.report
    var result: TaskResult? = null

    fun context() = execution.context()

    fun shouldYield(messages: List<AgentMessage>, pendingWork: Boolean = false): Boolean {
        if (pendingWork || messages.size <= history.size || messages.last().role != MessageRole.TOOL || !windowEnding()) return false
        if (messages.any { it.toolName == REPORT_TASK && it.toolStatus == ToolOutcomeStatus.SUCCEEDED }) return false
        val latest = messages.latestTaskPlan()
        return latest?.needsReview != true && latest?.handedBack != true
    }

    fun complete(messages: List<AgentMessage>, answer: String) {
        result = execution.complete(history + messages, answer)
    }
}

internal class TaskWindowEnded : Exception()
