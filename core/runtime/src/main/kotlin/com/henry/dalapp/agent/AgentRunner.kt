package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.util.UUID

private const val PENDING_WORK = "tool_work_pending"

/** In-flight work is owned by its tools, never by a model request or a persisted handle. */
interface TurnToolWork {
    val pending: Boolean
    val unconfirmed: Boolean
    fun recorded(receipt: AgentMessage)
    suspend fun settle(): List<AgentMessage>
}

/** A final answer cannot establish the outcome of work that was still pending. */
class IncompleteToolWork(val unconfirmed: Boolean) : Exception() {
    val detail = if (unconfirmed) "命令结果未确认。请先在对应设备上核对，再决定是否重试。"
        else "后台命令未成功完成，请查看命令记录并核对工作区。"
}

interface AgentTool {
    val definition: ToolDefinition
    val turnWork: TurnToolWork? get() = null
    val concludesTurn: Boolean get() = false
    val requiresSettledWork: Boolean get() = concludesTurn
    fun requiresApproval(mode: ApprovalMode): Boolean = !definition.readOnly && mode == ApprovalMode.ASK
    /** Pure admission. Opt in only if preparation and execution are concurrent-safe and cannot ask for approval. */
    fun supportsParallelExecution(arguments: JsonObject): Boolean = false
    /** Read-only admission may switch to the dispatcher that owns the policy snapshot. */
    suspend fun parallelAdmission(arguments: JsonObject): ParallelToolAdmission? =
        if (supportsParallelExecution(arguments)) ParallelToolAdmission() else null
    /** Revalidate mutable authorization here before preparing a parallel call. Never prompt from a parallel lane. */
    suspend fun prepareParallel(arguments: JsonObject): PreparedTool = prepare(arguments)
    /** Pure routing only. Committing a batch must not connect, reserve resources or prepare later operations. */
    fun workspaceFor(arguments: JsonObject): ToolWorkspace? = null
    /** Read-only preparation, e.g. capture file versions before the approval dialog opens. */
    suspend fun prepare(arguments: JsonObject): PreparedTool = PreparedTool { execute(arguments) }
    suspend fun execute(arguments: JsonObject): ToolExecutionResult
}

/** Calls with the same non-null key execute in model order; null means an independent call. */
data class ParallelToolAdmission(val orderKey: String? = null)

/** The preview belongs to the pending approval only; it is not a model argument or a history receipt. */
class PreparedTool private constructor(
    val preview: JsonObject?,
    val failure: ToolExecutionResult?,
    val requiresExplicitApproval: Boolean,
    private val action: suspend () -> ToolExecutionResult,
) {
    constructor(preview: JsonObject? = null, action: suspend () -> ToolExecutionResult) : this(preview, null, false, action)
    constructor(preview: JsonObject, requiresExplicitApproval: Boolean, action: suspend () -> ToolExecutionResult) :
        this(preview, null, requiresExplicitApproval, action)
    constructor(failure: ToolExecutionResult) : this(null, failure, false, { failure }) {
        require(failure.status == ToolOutcomeStatus.FAILED)
    }
    internal fun guarded(current: suspend () -> Boolean) = PreparedTool(preview, failure, requiresExplicitApproval) {
        if (current()) action() else ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"ok":false,"error":"media_settings_changed"}""")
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

    internal var expression: ChatExpression? = null

    /** File-making tools keep their ordinary gate. They cannot bypass a stricter per-friend choice. */
    internal fun constrainMediaTool(name: String, permission: MediaPermission, current: suspend () -> Boolean) {
        val tool = map[name] ?: return
        if (permission == MediaPermission.DENY) {
            map.remove(name)
            return
        }
        register(object : AgentTool by tool {
            override fun requiresApproval(mode: ApprovalMode) = permission == MediaPermission.ASK || tool.requiresApproval(mode)
            override suspend fun prepare(arguments: JsonObject): PreparedTool {
                val prepared = tool.prepare(arguments)
                if (prepared.failure != null) return prepared
                return prepared.guarded(current)
            }
        })
    }

    fun definitions(): List<ToolDefinition> {
        val final = expression?.protocol?.definition ?: return map.values.map { it.definition }
        val definitions = map.values.map { if (it.definition.name == final.name) final else it.definition }
        return if (final.name in map) definitions else definitions + final
    }

    fun find(name: String): AgentTool? = map[name]

    private val work get() = map.values.mapNotNull { it.turnWork }.distinct()
    val hasPendingWork get() = work.any { it.pending || it.unconfirmed }
    internal val hasUnconfirmedWork get() = work.any { it.unconfirmed }

    /** A host observation has no model call id. It must never replace a receipt or invent a model action. */
    internal suspend fun settle(onEvent: suspend (AgentRunEvent.WorkFinished) -> Unit): Boolean {
        val outstanding = work.filter { it.pending }
        if (outstanding.isEmpty()) return !hasUnconfirmedWork
        return withContext(NonCancellable) {
            val receipts = outstanding.flatMap { it.settle() }
            for (receipt in receipts) onEvent(AgentRunEvent.WorkFinished(receipt))
            !hasPendingWork && receipts.all { it.toolStatus == ToolOutcomeStatus.SUCCEEDED }
        }
    }
}

/** Approval was granted, but the device owning the proposed change could not commit it. */
class ApprovalSaveFailed : Exception()

interface ApprovalRequester {
    suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean
    suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject): Boolean =
        requestApproval(call, tool)
}

sealed interface AgentRunEvent {
    data class AssistantCommitted(val message: AgentMessage) : AgentRunEvent
    /** Paid products completed before cancellation, not a replacement for the previous answer. */
    data class AssistantInterrupted(val message: AgentMessage) : AgentRunEvent
    data class ToolStarted(val call: ToolCall) : AgentRunEvent
    data class ParallelCompleted(val call: ToolCall) : AgentRunEvent
    data class ToolFinished(val message: AgentMessage) : AgentRunEvent
    data class WorkFinished(val message: AgentMessage) : AgentRunEvent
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
        // Only private chat hosts persist a baseline. Jobs and group runs have separate histories.
        contextRevisions: Map<String, Long>? = null,
        onEvent: suspend (AgentRunEvent) -> Unit = {},
    ): List<AgentMessage> {
        val working = initialHistory.toMutableList()
        val produced = ArrayList<AgentMessage>()

        val feedback = ToolLoopFeedback()
        val group = toolRegistry.find(GROUP_REPLY) != null
        var hasGroupMedia = false
        // A premature final reply is not a public message or a durable tool action. Only the
        // immediately following request needs this correction, outside the stored history cut.
        var finalCorrection = emptyList<AgentMessage>()
        suspend fun finishWork() {
            val success = toolRegistry.settle { event ->
                onEvent(event)
                produced.add(event.message)
            }
            currentCoroutineContext().ensureActive()
            if (!success) throw IncompleteToolWork(toolRegistry.hasUnconfirmedWork)
        }

        suspend fun step(): Boolean {
            currentCoroutineContext().ensureActive()
            val request = LlmChatRequest(preset, systemPrompt, working.toList(), toolRegistry.definitions(), conversationId, reasoningLevel, contextRevisions.orEmpty())
            val marker = beforeRequest(request)
            if (marker != null) {
                require(marker.role == MessageRole.CHECKPOINT)
                working.add(marker)
            }
            val draftId = UUID.randomUUID().toString()
            onStreamDraft(AgentMessage(id = draftId, role = MessageRole.ASSISTANT, isStreaming = true))
            val correctingFinal = finalCorrection.isNotEmpty()
            val prepared = when {
                correctingFinal -> request.copy(messages = working + finalCorrection).also {
                    requireContextFits(it)
                    finalCorrection = emptyList()
                }
                marker != null -> request.copy(messages = working.toList())
                else -> request
            }
            var retried = false
            val result = adapter.requestWithRetry(
                request = prepared,
                allowMediaOnly = hasGroupMedia,
                onEvent = { event ->
                    if (event is AgentRunEvent.ModelRetry) retried = true
                    onEvent(event)
                },
            ) { draft ->
                onStreamDraft(
                    AgentMessage(
                        id = draftId,
                        role = MessageRole.ASSISTANT,
                        content = draft.text,
                        thoughts = draft.thoughts,
                        toolCalls = draft.provisionalToolCalls.filterNot { it.name == toolRegistry.expression?.protocol?.definition?.name },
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

            // Check outstanding work before the host commits a final answer and retires its journal.
            if (result.toolCalls.isEmpty()) finishWork()
            // The successful media receipts are the reply. Do not replay a blank assistant row.
            if (hasGroupMedia && result.text.isBlank() && result.toolCalls.isEmpty()) return true

            // requestWithRetry validated the whole batch. Record the original route before any side
            // effects, including when the model omitted the workspace and the process dies mid-call.
            val arguments = result.toolCalls.map { AgentJson.parseToJsonElement(it.argumentsJson.ifBlank { "{}" }).jsonObject }
            val assistantMsg = AgentMessage(
                id = draftId,
                role = MessageRole.ASSISTANT,
                content = result.text,
                thoughts = result.thoughts,
                toolCalls = result.toolCalls.mapIndexed { index, call ->
                    call.copy(workspace = toolRegistry.find(call.name)?.workspaceFor(arguments[index]))
                },
                providerPayloadJson = result.providerPayloadJson,
                usage = result.usage?.let { usage ->
                    if (contextRevisions != null && !retried && usage.promptTokens > 0) {
                        usage.copy(measurement = ContextProjection.measure(prepared))
                    } else usage
                },
                modelName = preset.model,
                isStreaming = false,
            )
            val channel = toolRegistry.expression
            val media = channel?.takeIf { output ->
                result.toolCalls.indices.any { i ->
                    result.toolCalls[i].name == output.protocol.definition.name && output.protocol.handles(arguments[i])
                }
            }
            if (media != null) {
                // Reject the whole step before a sibling call could run. A group with committed work
                // products already has its own public attachment order and cannot start a second one.
                val plan = if (result.toolCalls.size == 1 && !hasGroupMedia) media.protocol.parse(arguments.single()) else null
                if (plan == null) throw InterruptedReply(CompletionState.INCOMPLETE, ReplyIssue.TOOL_ARGUMENTS)
                if (toolRegistry.hasUnconfirmedWork) throw IncompleteToolWork(true)
                if (toolRegistry.hasPendingWork) {
                    if (correctingFinal) throw IncompleteToolWork(false)
                    val call = result.toolCalls.single()
                    val rejected = toolResultMessage(call, ToolOutcomeStatus.FAILED, """{"ok":false,"error":"${PENDING_WORK}"}""")
                    finalCorrection = listOf(assistantMsg, feedback.forModel(call, rejected))
                    return false
                }
                suspend fun commit(content: ReplyContent) {
                    val message = content.message(assistantMsg)
                    check(message.validExpression())
                    onEvent(AgentRunEvent.AssistantCommitted(message))
                    produced.add(message)
                }
                val reply = media.send(result.toolCalls.single(), plan, approvalMode, approvalRequester,
                    draft = { onStreamDraft(it.message(assistantMsg, pending = true)) },
                    interrupted = { partial ->
                        val message = partial.message(assistantMsg)
                        check(message.validExpression())
                        onEvent(AgentRunEvent.AssistantInterrupted(message))
                    })
                commit(reply)
                return true
            }
            working.add(assistantMsg)
            produced.add(assistantMsg)
            onEvent(AgentRunEvent.AssistantCommitted(assistantMsg))

            if (result.toolCalls.isEmpty()) return true

            val calls = assistantMsg.toolCalls
            var turnConcluded = false
            suspend fun record(index: Int, toolMsg: AgentMessage) {
                val call = calls[index]
                val tool = toolRegistry.find(call.name)
                val replay = feedback.forModel(call, toolMsg)
                working.add(if (group) replay.forGroupReplay() else replay)
                // Only working may hold turn-private results. Neither host receives those bytes or rows.
                val retained = (tool as? TurnAttachmentTool)?.durableReceipt(toolMsg) ?: toolMsg.withoutTurnPrivateHistory()
                produced.add(retained)
                if (group && toolMsg.groupMedia().isNotEmpty()) hasGroupMedia = true
                onEvent(AgentRunEvent.ToolFinished(retained))
                tool?.turnWork?.recorded(retained)
                if (toolMsg.toolStatus == ToolOutcomeStatus.SUCCEEDED && tool?.concludesTurn == true) turnConcluded = true
            }
            suspend fun admitParallel(index: Int): ParallelToolAdmission? {
                val tool = toolRegistry.find(calls[index].name) ?: return null
                if (!tool.definition.readOnly || tool.concludesTurn || tool.requiresApproval(approvalMode)) return null
                return try {
                    tool.parallelAdmission(arguments[index])
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A failed classification cannot promote a call; normal preparation reports bad input.
                    null
                }
            }
            // A delivery cannot race a command declared later in the same response.
            val lastLaunch = calls.indexOfLast { call ->
                val tool = toolRegistry.find(call.name)
                tool?.turnWork != null && !tool.definition.readOnly
            }
            suspend fun execute(index: Int, parallel: Boolean = false) =
                executeSingleTool(calls[index], arguments[index], toolRegistry, approvalMode, approvalRequester,
                    parallel, launchAhead = index < lastLaunch)

            var next = 0
            while (next < calls.size) {
                currentCoroutineContext().ensureActive()
                val first = next++
                val admission = admitParallel(first)
                if (admission == null) {
                    onEvent(AgentRunEvent.ToolStarted(calls[first]))
                    record(first, execute(first))
                    continue
                }
                val admitted = mutableListOf(admission)
                while (next < calls.size) {
                    admitted += admitParallel(next) ?: break
                    next++
                }
                val batch = first until next
                val lanes = batch.groupBy { index -> admitted[index - first].orderKey ?: index }.values
                for (index in batch) onEvent(AgentRunEvent.ToolStarted(calls[index]))
                runParallel(batch, lanes, execute = { execute(it, parallel = true) },
                    completed = { onEvent(AgentRunEvent.ParallelCompleted(calls[it])) }, record = ::record)
            }
            if (turnConcluded || (toolRegistry.hasUnconfirmedWork && calls.any { toolRegistry.find(it.name)?.concludesTurn == true })) {
                finishWork()
            }
            return turnConcluded
        }

        try {
            while (!step()) currentCoroutineContext().ensureActive()
            return produced
        } finally {
            // Model failure, stop or an expired execution window: never detach a command from its owner.
            toolRegistry.settle(onEvent)
        }
    }

    /** Children own disjoint slots. Only the parent calls the host, and only in model order for storage. */
    private suspend fun runParallel(
        batch: IntRange,
        lanes: Collection<List<Int>>,
        execute: suspend (Int) -> AgentMessage,
        completed: suspend (Int) -> Unit,
        record: suspend (Int, AgentMessage) -> Unit,
    ) {
        val results = arrayOfNulls<AgentMessage>(batch.last - batch.first + 1)
        val done = Channel<Int>(results.size)
        val notified = BooleanArray(results.size)
        var next = batch.first
        suspend fun flush(final: Boolean) = withContext(NonCancellable) {
            while (next <= batch.last && (final || notified[next - batch.first])) {
                val index = next++
                results[index - batch.first]?.let { record(index, it) }
            }
        }
        try {
            coroutineScope {
                for (lane in lanes) launch {
                    try {
                        for (index in lane) {
                            currentCoroutineContext().ensureActive()
                            val message = execute(index)
                            // No suspension between returning a result and making it available to cleanup.
                            results[index - batch.first] = message
                            done.trySend(index)
                        }
                    } catch (e: CancellationException) {
                        // A child cancelling itself does not otherwise cancel a launch's siblings.
                        done.close(e)
                        throw e
                    }
                }
                repeat(results.size) {
                    val index = done.receive()
                    notified[index - batch.first] = true
                    completed(index)
                    if (index == next) flush(final = false)
                }
            }
        } finally {
            // coroutineScope has joined every writer. Omit cancelled slots; never synthesize a receipt.
            flush(final = true)
        }
    }

    private suspend fun executeSingleTool(
        call: ToolCall,
        parsedArgs: JsonObject,
        toolRegistry: ToolRegistry,
        approvalMode: ApprovalMode,
        approvalRequester: ApprovalRequester,
        parallel: Boolean,
        launchAhead: Boolean,
    ): AgentMessage {
        fun failure(message: String) = toolResultMessage(call, ToolOutcomeStatus.FAILED, buildJsonObject {
            call.workspace?.receiptFields()?.forEach { (key, value) -> put(key, value) }
            put("ok", JsonPrimitive(false))
            put("error", JsonPrimitive(message))
        }.toString())
        val tool = toolRegistry.find(call.name) ?: return failure("Unknown tool: ${call.name}")
        if (tool.requiresSettledWork && (launchAhead || toolRegistry.hasPendingWork)) return failure(PENDING_WORK)
        val execute = try {
            if (parallel) tool.prepareParallel(parsedArgs) else tool.prepare(parsedArgs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failure(e.message ?: "Tool preparation failed")
        }
        execute.failure?.let { return toolResultMessage(call, it.status, it.contentJson) }
        if (execute.requiresExplicitApproval || tool.requiresApproval(approvalMode)) {
            if (parallel) return failure("Parallel operation now requires approval; request it separately.")
            val approved = try {
                execute.preview?.let { approvalRequester.requestPreparedApproval(call, tool.definition, it) }
                    ?: approvalRequester.requestApproval(call, tool.definition)
            } catch (_: ApprovalSaveFailed) {
                return failure("The phone could not save the approved change. Check the current profile or skill before retrying.")
            }
            if (!approved) {
                return toolResultMessage(
                    call = call,
                    status = ToolOutcomeStatus.SKIPPED,
                    contentJson = buildJsonObject {
                        call.workspace?.receiptFields()?.forEach { (key, value) -> put(key, value) }
                        put("ok", JsonPrimitive(false))
                        put("approved", JsonPrimitive(false))
                        put("message", JsonPrimitive("User declined tool execution."))
                    }.toString(),
                )
            }
        }

        currentCoroutineContext().ensureActive()
        return try {
            val res = execute()
            toolResultMessage(call = call, status = res.status, contentJson = res.contentJson, attachments = res.attachments)
                .copy(privateToTurn = res.privateToTurn)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failure(e.message ?: "Tool execution failed")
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
        toolCallId = call.wireId(),
        toolName = call.name,
        toolStatus = status,
    )
}
