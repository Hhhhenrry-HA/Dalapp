package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject

class TaskPlanProjection(private val conversationId: String) {
    private val active = MutableStateFlow<TaskPlanUiState?>(null)
    val state = active.asStateFlow()
    private var finished = false

    fun onToolFinished(event: AgentRunEvent.ToolFinished) {
        val message = event.message
        if (finished || message.role != MessageRole.TOOL || message.toolName != TASK_PLAN_TOOL_NAME ||
            message.toolStatus != ToolOutcomeStatus.SUCCEEDED || message.toolCallId.isNullOrBlank()) return
        val receipt = try { AgentJson.parseToJsonElement(message.content) as? JsonObject }
            catch (_: IllegalArgumentException) { null } ?: return
        val steps = TaskPlanTool.steps(receipt) ?: return
        active.value = TaskPlanUiState(conversationId, steps)
    }

    fun finish() {
        finished = true
        active.value = null
    }
}

data class TaskPlanUiState(val conversationId: String, val steps: List<PlanStep>) {
    val done = steps.count { it.status == "completed" }
    val current = steps.firstOrNull { it.status == "in_progress" }
    val next = steps.firstOrNull { it.status == "pending" }
}
