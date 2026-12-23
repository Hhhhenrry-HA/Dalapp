package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DeliverResponseContractTest {

    @Test
    fun activationRequiresEnabledSettingAndModelToolSupport() {
        val toolModel = ModelPreset(name = "Tools", model = "m", supportsTools = true)
        val noToolModel = ModelPreset(name = "NoTools", model = "m", supportsTools = false)
        assertFalse(DeliverResponseProtocol.isActive(DeliverResponseConfig(enabled = false), toolModel))
        assertFalse(DeliverResponseProtocol.isActive(DeliverResponseConfig(enabled = true), noToolModel))
        assertTrue(DeliverResponseProtocol.isActive(DeliverResponseConfig(enabled = true), toolModel))
    }

    @Test
    fun configTracksDefaultAndOverrideStates() {
        val defaultCfg = DeliverResponseConfig(enabled = true, workRequirements = null)
        assertFalse(defaultCfg.isOverridden)
        assertEquals(DeliverResponseProtocol.DEFAULT_WORK_REQUIREMENTS, defaultCfg.effectiveWorkRequirements)

        val customCfg = defaultCfg.copy(workRequirements = "Custom brief")
        assertTrue(customCfg.isOverridden)
        assertEquals("Custom brief", customCfg.effectiveWorkRequirements)

        val restoredCfg = customCfg.copy(workRequirements = null)
        assertFalse(restoredCfg.isOverridden)
        assertEquals(DeliverResponseProtocol.DEFAULT_WORK_REQUIREMENTS, restoredCfg.effectiveWorkRequirements)
    }

    @Test
    fun preludeMatchesOnlyLocalCallsAndReplaysAsToolTurns() {
        val user = AgentMessage(role = MessageRole.USER, content = "Hello")
        val plainNotice = AgentMessage(role = MessageRole.NOTICE, content = "Local notice")
        val prelude = DeliverResponseProtocol.buildPreludeMessages(random = Random(7), callPrefix = "abc12345", now = 1000L)
        assertEquals(4, prelude.size)
        val history = listOf(user, plainNotice) + prelude

        val matched = DeliverResponseProtocol.matchPreludeAt(history, 2)
        assertNotNull(matched)
        assertEquals(prelude, matched!!.messages)
        assertNull(DeliverResponseProtocol.matchPreludeAt(history, 0))

        // The model calling the same tools itself is real work, not the local prelude.
        val modelCalls = prelude.map { message ->
            message.copy(
                toolCalls = message.toolCalls.map { it.copy(id = it.id.replace("delivery-", "call_")) },
                toolCallId = message.toolCallId?.replace("delivery-", "call_"),
            )
        }
        assertNull(DeliverResponseProtocol.matchPreludeAt(modelCalls, 0))

        val projected = HistoryProjector.projectForModel(history)
        assertEquals(
            listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.TOOL, MessageRole.ASSISTANT, MessageRole.TOOL),
            projected.map { it.role },
        )
    }

    @Test
    fun deliveredBodyExtractsOnlySucceededValidStringBody() {
        val validCall = ToolCall(
            id = "d1",
            name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            argumentsJson = """{"body":"# Delivered\n\nDone."}""",
        )
        val okReceipt = AgentMessage(
            role = MessageRole.TOOL,
            toolCallId = "d1",
            toolName = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            toolStatus = ToolOutcomeStatus.SUCCEEDED,
            content = DeliverResponseProtocol.DELIVERY_RECEIPT,
        )
        assertEquals("# Delivered\n\nDone.", DeliverResponseProtocol.deliveredBodyOrNull(validCall, okReceipt))

        for (status in listOf(
            ToolOutcomeStatus.PENDING,
            ToolOutcomeStatus.RUNNING,
            ToolOutcomeStatus.AWAITING_APPROVAL,
            ToolOutcomeStatus.FAILED,
            ToolOutcomeStatus.SKIPPED,
            ToolOutcomeStatus.STOPPED,
            ToolOutcomeStatus.UNCONFIRMED,
        )) {
            assertNull(DeliverResponseProtocol.deliveredBodyOrNull(validCall, okReceipt.copy(toolStatus = status)))
        }
        assertNull(DeliverResponseProtocol.deliveredBodyOrNull(validCall, null))
        for (invalidReceipt in listOf(okReceipt.copy(isError = true), okReceipt.copy(privateToTurn = true),
            okReceipt.copy(isStreaming = true), okReceipt.copy(toolName = "another_tool"), okReceipt.copy(toolCallId = "another-call"))) {
            assertNull(DeliverResponseProtocol.deliveredBodyOrNull(validCall, invalidReceipt))
        }
        assertEquals("# Delivered\n\nDone.", DeliverResponseProtocol.deliveredBodyOrNull(
            validCall.copy(providerId = "provider-call"), okReceipt.copy(toolCallId = "provider-call")))
        assertNull(DeliverResponseProtocol.deliveredBodyOrNull(validCall.copy(argumentsJson = """{"body":123}"""), okReceipt))
        assertNull(DeliverResponseProtocol.deliveredBodyOrNull(validCall.copy(argumentsJson = """{}"""), okReceipt))
        assertNull(DeliverResponseProtocol.deliveredBodyOrNull(validCall.copy(argumentsJson = "{bad"), okReceipt))
        for (invalid in listOf("""{"body":""}""", """{"body":" \n\t "}""")) {
            assertNull(DeliverResponseProtocol.deliveredBodyOrNull(validCall.copy(argumentsJson = invalid), okReceipt))
        }
        val indented = validCall.copy(argumentsJson = """{"body":"    code\n"}""")
        assertEquals("    code\n", DeliverResponseProtocol.deliveredBodyOrNull(indented, okReceipt))
    }

    @Test
    fun deliverResponseConcludesTurnRunsSiblingToolsAndKeepsExecutionApprovalSeparate() = runTest {
        var sideEffectRan = 0
        val approvalAskedFor = mutableListOf<String>()
        val sideEffectTool = object : AgentTool {
            override val definition = ToolDefinition(
                name = "write_note",
                description = "write note",
                parametersSchema = buildJsonObject { put("type", JsonPrimitive("object")) },
                readOnly = false,
            )

            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                sideEffectRan++
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, """{"ok":true}""")
            }
        }
        var modelRounds = 0
        val adapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                modelRounds++
                val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock", statusCode = 200)
                return LlmChatResult(
                    text = "",
                    toolCalls = listOf(
                        ToolCall(id = "c_side", name = "write_note", argumentsJson = "{}"),
                        ToolCall(
                            id = "c_deliver",
                            name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
                            argumentsJson = """{"body":"Final markdown answer"}""",
                        ),
                    ),
                    requestLog = log,
                )
            }

            override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
        }

        val tools = createDeliverResponseTools(DeliverResponseConfig(enabled = true)) + sideEffectTool
        val runner = AgentRunner(adapter)
        val produced = runner.run(
            preset = ModelPreset(name = "Test", model = "test", supportsTools = true),
            systemPrompt = DeliverResponseProtocol.systemPrompt(DalappPrompts.buildSystemPrompt()),
            initialHistory = listOf(AgentMessage(role = MessageRole.USER, content = "task")),
            toolRegistry = ToolRegistry(tools),
            approvalMode = ApprovalMode.ASK,
            approvalRequester = object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean {
                    approvalAskedFor.add(call.name)
                    return true
                }
            },
        )

        assertEquals(1, modelRounds)
        assertEquals(1, sideEffectRan)
        assertEquals(listOf("write_note"), approvalAskedFor)
        val receipts = ToolReceipts(produced)
        val assistant = produced.first { it.role == MessageRole.ASSISTANT }
        assertEquals("Final markdown answer", DeliverResponseProtocol.deliveredBodyOrNull(assistant, receipts))
    }

    @Test
    fun invalidDeliverResponseBodyFailsAndContinuesLoopForRetry() = runTest {
        var rounds = 0
        val adapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                rounds++
                val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock", statusCode = 200)
                val invalid = listOf("""{"body":42}""", """{"body":""}""", """{"body":" \n\t "}""")
                return if (rounds <= invalid.size) {
                    LlmChatResult(
                        text = "",
                        toolCalls = listOf(
                            ToolCall(id = "bad-$rounds", name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, argumentsJson = invalid[rounds - 1]),
                        ),
                        requestLog = log,
                    )
                } else {
                    LlmChatResult(
                        text = "",
                        toolCalls = listOf(
                            ToolCall(id = "good", name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, argumentsJson = """{"body":"Retried answer"}"""),
                        ),
                        requestLog = log,
                    )
                }
            }

            override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
        }

        val runner = AgentRunner(adapter)
        val produced = runner.run(
            preset = ModelPreset(name = "Test", model = "test", supportsTools = true),
            systemPrompt = "sys",
            initialHistory = listOf(AgentMessage(role = MessageRole.USER, content = "hi")),
            toolRegistry = ToolRegistry(createDeliverResponseTools(DeliverResponseConfig(enabled = true))),
            approvalMode = ApprovalMode.ASK,
            approvalRequester = object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean =
                    throw AssertionError("deliver_response must not request tool-execution approval")
            },
        )

        assertEquals(4, rounds)
        val receipts = ToolReceipts(produced)
        val assistants = produced.filter { it.role == MessageRole.ASSISTANT }
        for (attempt in assistants.dropLast(1)) {
            assertEquals(ToolOutcomeStatus.FAILED, receipts[attempt.id].values.single().toolStatus)
            assertNull(DeliverResponseProtocol.deliveredBodyOrNull(attempt, receipts))
        }
        assertEquals("Retried answer", DeliverResponseProtocol.deliveredBodyOrNull(assistants.last(), receipts))
    }

    @Test
    fun summaryRecordsSkipPreludeAndKeepDeliveredMarkdownBody() {
        val user = AgentMessage(role = MessageRole.USER, content = "Summarize this")
        val prelude = DeliverResponseProtocol.buildPreludeMessages(random = Random(3), callPrefix = "sum12345", now = 1000L)
        val deliverCall = ToolCall(
            id = "call_del",
            name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            argumentsJson = """{"body":"Actual delivered reply content."}""",
        )
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, content = "", toolCalls = listOf(deliverCall))
        val receipt = AgentMessage(
            role = MessageRole.TOOL,
            toolCallId = "call_del",
            toolName = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            toolStatus = ToolOutcomeStatus.SUCCEEDED,
            content = DeliverResponseProtocol.DELIVERY_RECEIPT,
        )

        val records = SummaryRecords.from("", listOf(user) + prelude + listOf(assistant, receipt), emptyList(), emptySet())
        assertTrue(records.archive.contains("Actual delivered reply content."))
        assertFalse(records.archive.contains(DeliverResponseProtocol.READ_REQUIREMENTS_TOOL))
        assertFalse(records.archive.contains(DeliverResponseProtocol.REQUEST_APPROVAL_TOOL))
        assertFalse(records.archive.contains(DeliverResponseProtocol.DELIVERY_RECEIPT))
    }
}
