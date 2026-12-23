package com.henry.dalapp.agent

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TurnAttachmentToolTest {
    @Test fun singleGroupFileBecomesAReadableTurnHandleWithoutDisplacingTheCurrentInput() = runTest {
        val current = MessageAttachment(name = "same.bin", mimeType = "application/octet-stream", localPath = "/private/current", sizeBytes = 2)
        val published = current.copy(id = "other", localPath = "/private/other")
        val select = buildJsonObject { put("message_id", "public"); put("index", 2) }
        var transfers = 0
        val tool = TurnAttachmentTool(listOf(current), { message, index ->
            transfers++
            yield()
            published.takeIf { message == "public" && index == 2 }
        }) { file, offset, size ->
            val bytes = if (file.id == current.id) byteArrayOf(1, 2) else byteArrayOf(3, 4)
            bytes.copyOfRange(offset.toInt(), offset.toInt() + size)
        }
        assertNull(tool.source(published.id))
        assertFalse(tool.supportsParallelExecution(select))
        for (bad in listOf(JsonObject(select + ("id" to JsonPrimitive(current.id))), JsonObject(select - "index"),
            JsonObject(select + ("index" to JsonPrimitive(0))), JsonObject(select + ("index" to JsonPrimitive("2"))))) {
            assertEquals(ToolOutcomeStatus.FAILED, tool.execute(bad).status)
        }
        assertEquals(0, transfers)
        val first = async { tool.execute(select) }
        val again = async { tool.execute(select) }
        val file = AgentJson.parseToJsonElement(first.await().contentJson).jsonObject.getValue("file").jsonObject
        assertEquals(first.await(), again.await())
        assertEquals(1, transfers)
        assertEquals(setOf("id", "name", "mime", "size"), file.keys)
        assertEquals(JsonPrimitive(published.id), file["id"])
        val read = tool.execute(buildJsonObject { put("id", published.id); put("offset", 1) })
        assertEquals(JsonPrimitive("BA=="), AgentJson.parseToJsonElement(read.contentJson).jsonObject["data"])
        assertArrayEquals(byteArrayOf(3, 4), tool.workingCopy(published.id))
        assertArrayEquals(byteArrayOf(1, 2), tool.workingCopy(current.id))
        val next = TurnAttachmentTool(listOf(current)) { _, _, _ -> error("Not a turn handle") }
        assertNull(next.source(published.id))
        assertEquals(ToolOutcomeStatus.FAILED, next.execute(select).status)
    }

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
                        assertTrue(receipt.privateToTurn)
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
