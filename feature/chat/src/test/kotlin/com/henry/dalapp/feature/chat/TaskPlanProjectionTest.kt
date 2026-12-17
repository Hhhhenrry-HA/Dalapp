package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class TaskPlanProjectionTest {
    @Test fun displayFollowsSuccessfulReceiptsAndCannotReviveAfterFinish() = runBlocking {
        val projection = TaskPlanProjection("a")
        val request = AgentJson.parseToJsonElement("""{"steps":[{"title":"读取资料","status":"completed"},{"title":"整理文档","status":"in_progress"}]}""").jsonObject
        val result = TaskPlanTool.execute(request)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, result.status)
        val receipt = AgentMessage(role = MessageRole.TOOL, toolCallId = "1", toolStatus = result.status,
            content = result.contentJson, toolName = TaskPlanTool.definition.name)
        fun accept(message: AgentMessage) = projection.onToolFinished(AgentRunEvent.ToolFinished(message))
        accept(receipt.copy(toolName = "other"))
        accept(receipt.copy(toolStatus = ToolOutcomeStatus.SKIPPED))
        accept(receipt.copy(role = MessageRole.ASSISTANT))
        assertNull(projection.state.value)
        accept(receipt)
        val state = requireNotNull(projection.state.value)
        assertEquals(1, state.done)
        assertEquals("整理文档", state.current?.title)
        assertEquals("a", state.conversationId)
        assertNull(TaskPlanProjection("b").state.value)
        val invalid = TaskPlanTool.execute(AgentJson.parseToJsonElement("""{"steps":[{"title":"a","status":"in_progress"},{"title":"b","status":"in_progress"}]}""").jsonObject)
        assertEquals(ToolOutcomeStatus.FAILED, invalid.status)
        accept(receipt.copy(content = invalid.contentJson, toolStatus = invalid.status))
        assertEquals(state, projection.state.value)
        projection.finish()
        accept(receipt)
        assertNull(projection.state.value)
    }
}
