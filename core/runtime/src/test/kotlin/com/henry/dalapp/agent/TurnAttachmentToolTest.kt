package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class TurnAttachmentToolTest {
    @Test fun fileBytesAreVisibleToTheCurrentModelCallButNotToLaterHistory() = runTest {
        val current = MessageAttachment(name = "current.bin", mimeType = "application/octet-stream", localPath = "", sizeBytes = 3)
        val older = current.copy(id = "old", name = "old.bin")
        val tool = TurnAttachmentTool(listOf(current)) { file, offset, length ->
            assertEquals(current, file)
            assertEquals(0L, offset)
            assertEquals(3, length)
            byteArrayOf(1, 2, 3)
        }
        val oldResult = tool.execute(JsonObject(mapOf("id" to JsonPrimitive(older.id))))
        assertEquals(ToolOutcomeStatus.FAILED, oldResult.status)
        val preset = ModelPreset(name = "test", model = "test")
        val log = RequestLogEntry(provider = preset.provider, model = preset.model, url = "mock")
        val question = AgentMessage(role = MessageRole.USER, attachments = listOf(current))
        var requests = 0
        val adapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult =
                when (++requests) {
                    1 -> LlmChatResult("", toolCalls = listOf(ToolCall("file-call", tool.definition.name,
                        JsonObject(mapOf("id" to JsonPrimitive(current.id))).toString())), requestLog = log)
                    2 -> {
                        val receipt = request.messages.single { it.role == MessageRole.TOOL }
                        assertEquals("AQID", AgentJson.parseToJsonElement(receipt.content).jsonObject.getValue("data").jsonPrimitive.content)
                        LlmChatResult("Read the file.", requestLog = log)
                    }
                    else -> error("Unexpected request")
                }
            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
        }
        val events = mutableListOf<AgentRunEvent>()
        val result = AgentRunner(adapter).run(preset, "", listOf(question), ToolRegistry(listOf(tool)), ApprovalMode.ASK,
            object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean = error("Read-only")
            }, onStreamDraft = {}, onEvent = { events += it })
        val receipt = events.filterIsInstance<AgentRunEvent.ToolFinished>().single().message
        assertEquals(receipt, result.single { it.role == MessageRole.TOOL })
        assertEquals(result.first().toolCalls.single().id, receipt.toolCallId)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, receipt.toolStatus)
        assertFalse(AgentJson.parseToJsonElement(receipt.content).jsonObject.containsKey("data"))
    }
}
