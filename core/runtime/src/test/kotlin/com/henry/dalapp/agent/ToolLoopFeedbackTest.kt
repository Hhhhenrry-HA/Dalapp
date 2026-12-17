package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ToolLoopFeedbackTest {
    @Test fun repeatedSuccessOnlyHintsTheModelAndContinuesPastTwelveRounds() = runTest {
        var round = 0
        val hints = mutableListOf<Int>()
        val adapter = object : LlmAdapter {
            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                check(round <= 20)
                if (request.messages.lastOrNull()?.content?.contains("reminder") == true) hints += round
                val args = if (round % 2 == 0) """{"x":1,"y":2}""" else """{"y":2,"x":1}"""
                val calls = if (round == 20) emptyList() else listOf(ToolCall("$round", "read", args))
                round++
                return LlmChatResult(if (calls.isEmpty()) "done" else "", toolCalls = calls,
                    requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"))
            }
        }
        val tool = object : AgentTool {
            override val definition = ToolDefinition("read", "read", JsonObject(emptyMap()), readOnly = true)
            override suspend fun execute(arguments: JsonObject) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
        }
        val result = AgentRunner(adapter).run(ModelPreset(name = "Test", model = "mock"), "", emptyList(),
            ToolRegistry(listOf(tool)), ApprovalMode.AUTO, object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("unexpected approval")
            }, onEvent = { if (it is AgentRunEvent.ToolFinished) assertEquals("{}", it.message.content) })
        assertEquals(listOf(3, 5, 8), hints)
        assertEquals(20, result.count { it.role == MessageRole.TOOL && it.content == "{}" })
        assertEquals("done", result.last().content)
    }

    @Test fun errorsAreGroupedByToolAndReasonNotArgumentsAndDoNotSpam() {
        val feedback = ToolLoopFeedback()
        val errors = listOf("a", "a", "b", "b", "b", "b", "b", "b", "a", "a", "a")
        val hints = errors.mapIndexedNotNull { index, error ->
            val receipt = AgentMessage(role = MessageRole.TOOL, toolStatus = ToolOutcomeStatus.FAILED,
                content = """{"stderr":"$error","stdout":"$index"}""")
            val call = ToolCall("$index", "shell", """{"n":$index}""")
            index.takeIf { feedback.forModel(call, receipt).content.contains("reminder") }
        }
        assertEquals(listOf(4, 10), hints)
    }

    @Test fun changedArgumentsSkippedCallsAndDifferentToolsBreakStreaks() {
        val feedback = ToolLoopFeedback()
        val success = AgentMessage(role = MessageRole.TOOL, toolStatus = ToolOutcomeStatus.SUCCEEDED, content = "{}")
        val call = ToolCall("a", "read", """{"pages":[1,2]}""")
        repeat(2) { assertSame(success, feedback.forModel(call, success)) }
        val other = call.copy(argumentsJson = """{"pages":[2,1]}""")
        repeat(2) { assertSame(success, feedback.forModel(other, success)) }
        feedback.forModel(other, success.copy(toolStatus = ToolOutcomeStatus.SKIPPED))
        repeat(2) { assertSame(success, feedback.forModel(other, success)) }
        assertSame(success, feedback.forModel(other.copy(name = "list"), success))
    }
}
