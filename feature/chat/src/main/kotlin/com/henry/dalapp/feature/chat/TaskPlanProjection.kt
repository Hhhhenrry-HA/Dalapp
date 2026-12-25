package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentRunEvent
import com.henry.dalapp.agent.TaskPlan
import com.henry.dalapp.agent.TaskPlanTool
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class TaskPlanProjection(private val runId: String) {
    private val active = MutableStateFlow<TaskPlanUiState?>(null)
    val state = active.asStateFlow()
    private var finished = false

    fun resume(plan: TaskPlan) {
        if (!finished) active.value = TaskPlanUiState(runId, plan)
    }

    fun onToolFinished(event: AgentRunEvent.ToolFinished): TaskPlan? {
        if (finished) return null
        val plan = TaskPlanTool.fromReceipt(event.message) ?: return null
        active.value = TaskPlanUiState(runId, plan)
        return plan
    }

    fun finish() {
        finished = true
        active.value = null
    }
}

data class TaskPlanUiState(val runId: String, val plan: TaskPlan)
