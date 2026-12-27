package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolTimeline
import com.henry.dalapp.agent.*
import org.junit.Assert.*
import org.junit.Test

class TaskPlanProjectionTest {
    @Test fun displayFollowsSuccessfulReceiptsAndCannotReviveAfterFinish() {
        val projection = TaskPlanProjection("run-a")
        val receipt = planReceipt()
        fun accept(message: AgentMessage) = projection.onToolFinished(AgentRunEvent.ToolFinished(message))
        accept(receipt.copy(toolName = "other"))
        accept(receipt.copy(toolStatus = ToolOutcomeStatus.SKIPPED))
        accept(receipt.copy(role = MessageRole.ASSISTANT))
        accept(receipt.copy(content = """{"steps":[{"title":"old","status":"completed"}]}"""))
        assertNull(projection.state.value)
        accept(receipt)
        val state = requireNotNull(projection.state.value)
        assertEquals("run-a", state.runId)
        assertEquals("整理可交付的调研报告", state.plan.goal)
        assertEquals(listOf(PlanCriterion("有出处", true)), state.plan.criteria)
        assertEquals(listOf(PlanStep("整理文档", "completed")), state.plan.steps)
        assertEquals("active", state.plan.status) // A completed step is not a completed goal.
        assertNull(TaskPlanProjection("run-b").state.value)
        accept(receipt.copy(content = "not JSON"))
        assertEquals(state, projection.state.value)
        accept(planReceipt(status = "waiting", reason = "等待确认预算"))
        assertEquals("waiting", projection.state.value?.plan?.status)
        assertEquals("等待确认预算", projection.state.value?.plan?.reason)
        projection.finish()
        accept(receipt)
        assertNull(projection.state.value)
    }

    @Test fun pagedHistoricalReceiptCanBeReadWithoutItsToolCall() {
        val receipt = planReceipt()
        val timeline = ToolTimeline(listOf(receipt)) // Older page starts after the originating batch.
        val step = timeline.activity(timeline.rows.single(), generating = false)?.steps?.single()
        assertNull(step?.call)
        assertEquals(receipt, step?.receipt)
        assertEquals("整理可交付的调研报告", step?.receipt?.let(TaskPlanTool::fromReceipt)?.goal)
    }
}

internal fun planReceipt(status: String = "active", reason: String? = null) = AgentMessage(
    role = MessageRole.TOOL,
    toolCallId = "plan-call",
    toolName = TASK_PLAN_TOOL_NAME,
    toolStatus = ToolOutcomeStatus.SUCCEEDED,
    content = """{"goal":"整理可交付的调研报告","status":"$status",
        "steps":[{"title":"整理文档","status":"completed"}],"criteria":[{"title":"有出处","met":true}]${
        reason?.let { ",\"reason\":\"$it\"" }.orEmpty()
    }}""",
)
