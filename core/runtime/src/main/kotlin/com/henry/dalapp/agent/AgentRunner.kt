package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.util.UUID

interface AgentTool {
    val definition: ToolDefinition
    val concludesTurn: Boolean get() = false
    fun requiresApproval(mode: ApprovalMode): Boolean = !definition.readOnly && mode == ApprovalMode.ASK
    /** Read-only preparation, e.g. capture file versions before the approval dialog opens. */
    suspend fun prepare(arguments: JsonObject): PreparedTool = PreparedTool { execute(arguments) }
    suspend fun execute(arguments: JsonObject): ToolExecutionResult
}

/** The preview belongs to the pending approval only; it is not a model argument or a history receipt. */
class PreparedTool private constructor(
    val preview: JsonObject?,
    val failure: ToolExecutionResult?,
    private val action: suspend () -> ToolExecutionResult,
) {
    constructor(preview: JsonObject? = null, action: suspend () -> ToolExecutionResult) : this(preview, null, action)
    constructor(failure: ToolExecutionResult) : this(null, failure, { failure }) {
        require(failure.status == ToolOutcomeStatus.FAILED)
    }
    suspend operator fun invoke(): ToolExecutionResult = action()
}

class ToolRegistry(tools: List<AgentTool> = emptyList()) {
    private val map = LinkedHashMap<String, AgentTool>()

    init {
        tools.forEach(::register)
    }

    fun register(tool: AgentTool) {
        map[tool.definition.name] = tool
    }

    fun definitions(): List<ToolDefinition> = map.values.map { it.definition }

    fun find(name: String): AgentTool? = map[name]
}

interface ApprovalRequester {
    suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean
    suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject): Boolean =
        requestApproval(call, tool)
}

sealed interface AgentRunEvent {
    data class AssistantCommitted(val message: AgentMessage) : AgentRunEvent
    data class ToolStarted(val call: ToolCall) : AgentRunEvent
    data class ToolFinished(val message: AgentMessage) : AgentRunEvent
    data class RequestLogged(val log: RequestLogEntry) : AgentRunEvent
    data class ModelRetry(
        val status: Int?, val attempt: Int, val limit: Int, val waitMs: Long,
        val issue: ReplyIssue? = null, val continuing: Boolean = false,
    ) : AgentRunEvent
}

class InterruptedReply(val state: CompletionState, val issue: ReplyIssue = ReplyIssue.INCOMPLETE) :
    java.io.IOException(issue.label)

/**
 * 唯一主执行循环：
 * - 流式输出期间仅回调草稿，不提前执行工具；
 * - 仅在流结束后校验工具参数 JSON 合法性并执行；
 * - 非只读工具在 ASK 模式下先请求确认，拒绝记录真实 SKIPPED 回执；
 * - 取消（CancellationException）立即向上传播，绝不伪造成功回执。
 */
class AgentRunner(
    private val adapter: LlmAdapter,
) {
    suspend fun run(
        preset: ModelPreset,
        systemPrompt: String,
        initialHistory: List<AgentMessage>,
        toolRegistry: ToolRegistry,
        approvalMode: ApprovalMode,
        approvalRequester: ApprovalRequester,
        conversationId: String? = null,
        reasoningLevel: ReasoningLevel = preset.reasoningLevel,
        beforeRequest: suspend (LlmChatRequest) -> AgentMessage? = { null },
        onStreamDraft: (AgentMessage) -> Unit = {},
        onEvent: suspend (AgentRunEvent) -> Unit = {},
    ): List<AgentMessage> {
        val working = initialHistory.toMutableList()
        val produced = ArrayList<AgentMessage>()

        val feedback = ToolLoopFeedback()
        while (true) {
            currentCoroutineContext().ensureActive()
            val request = LlmChatRequest(preset, systemPrompt, working.toList(), toolRegistry.definitions(), conversationId, reasoningLevel)
            val marker = beforeRequest(request)
            if (marker != null) {
                require(marker.role == MessageRole.CHECKPOINT)
                working.add(marker)
            }
            val draftId = UUID.randomUUID().toString()
            onStreamDraft(AgentMessage(id = draftId, role = MessageRole.ASSISTANT, isStreaming = true))
            val result = adapter.requestWithRetry(
                request = if (marker == null) request else request.copy(messages = working.toList()),
                onEvent = onEvent,
            ) { draft ->
                onStreamDraft(
                    AgentMessage(
                        id = draftId,
                        role = MessageRole.ASSISTANT,
                        content = draft.text,
                        thoughts = draft.thoughts,
                        toolCalls = draft.provisionalToolCalls,
                        modelName = preset.model,
                        isStreaming = true,
                    ),
                )
            }

            currentCoroutineContext().ensureActive()
            onEvent(AgentRunEvent.RequestLogged(result.requestLog))
            if (result.completionState != CompletionState.COMPLETE) {
                // A disconnected stream may still contain perfectly parseable tool arguments.
                throw InterruptedReply(result.completionState)
            }

            val assistantMsg = AgentMessage(
                id = draftId,
                role = MessageRole.ASSISTANT,
                content = result.text,
                thoughts = result.thoughts,
                toolCalls = result.toolCalls,
                providerPayloadJson = result.providerPayloadJson,
                usage = result.usage,
                modelName = preset.model,
                isStreaming = false,
            )
            working.add(assistantMsg)
            produced.add(assistantMsg)
            onEvent(AgentRunEvent.AssistantCommitted(assistantMsg))

            if (result.toolCalls.isEmpty()) {
                return produced
            }

            var turnConcluded = false
            for (call in result.toolCalls) {
                currentCoroutineContext().ensureActive()
                onEvent(AgentRunEvent.ToolStarted(call))
                val toolMsg = executeSingleTool(call, toolRegistry, approvalMode, approvalRequester)
                working.add(feedback.forModel(call, toolMsg))
                produced.add(toolMsg)
                onEvent(AgentRunEvent.ToolFinished(toolMsg))
                if (toolMsg.toolStatus == ToolOutcomeStatus.SUCCEEDED &&
                    toolRegistry.find(call.name)?.concludesTurn == true
                ) {
                    turnConcluded = true
                }
            }
            if (turnConcluded) {
                return produced
            }
        }
    }

    private suspend fun executeSingleTool(
        call: ToolCall,
        toolRegistry: ToolRegistry,
        approvalMode: ApprovalMode,
        approvalRequester: ApprovalRequester,
    ): AgentMessage {
        val tool = toolRegistry.find(call.name)
            ?: return toolResultMessage(
                call = call,
                status = ToolOutcomeStatus.FAILED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("error", JsonPrimitive("Unknown tool: ${call.name}"))
                }.toString(),
            )

        val parsedArgs = try {
            AgentJson.parseToJsonElement(call.argumentsJson.ifBlank { "{}" }).jsonObject
        } catch (e: Throwable) {
            return toolResultMessage(
                call = call,
                status = ToolOutcomeStatus.FAILED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("error", JsonPrimitive("Invalid JSON tool arguments: ${e.message}"))
                }.toString(),
            )
        }

        val execute = try {
            tool.prepare(parsedArgs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return toolResultMessage(call, ToolOutcomeStatus.FAILED, buildJsonObject {
                put("ok", JsonPrimitive(false))
                put("error", JsonPrimitive(e.message ?: "Tool preparation failed"))
            }.toString())
        }
        execute.failure?.let { return toolResultMessage(call, it.status, it.contentJson) }
        if (tool.requiresApproval(approvalMode)) {
            val approved = execute.preview?.let { approvalRequester.requestPreparedApproval(call, tool.definition, it) }
                ?: approvalRequester.requestApproval(call, tool.definition)
            if (!approved) {
                return toolResultMessage(
                    call = call,
                    status = ToolOutcomeStatus.SKIPPED,
                    contentJson = buildJsonObject {
                        put("ok", JsonPrimitive(false))
                        put("approved", JsonPrimitive(false))
                        put("message", JsonPrimitive("User declined tool execution."))
                    }.toString(),
                )
            }
        }

        return try {
            val res = execute()
            toolResultMessage(call = call, status = res.status, contentJson = res.contentJson, attachments = res.attachments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            toolResultMessage(
                call = call,
                status = ToolOutcomeStatus.FAILED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("error", JsonPrimitive(e.message ?: "Tool execution failed"))
                }.toString(),
            )
        }
    }

    private fun toolResultMessage(
        call: ToolCall,
        status: ToolOutcomeStatus,
        contentJson: String,
        attachments: List<MessageAttachment> = emptyList(),
    ): AgentMessage = AgentMessage(
        role = MessageRole.TOOL,
        content = contentJson,
        attachments = attachments,
        toolCallId = call.providerId?.ifBlank { call.id } ?: call.id,
        toolName = call.name,
        toolStatus = status,
    )
}
