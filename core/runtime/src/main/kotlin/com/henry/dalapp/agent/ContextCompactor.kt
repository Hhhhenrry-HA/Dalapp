package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

class CompactionFailure(val reason: String, val marker: AgentMessage? = null) : Exception(reason)

private fun ModelPreset.usableContextInputLimit(): Int = ContextBudget.inputLimit(this).also { limit ->
    if (limit == 0) throw CompactionFailure("回复预留已占满上下文。请调低最大输出或增大上下文窗口。")
}

private fun requireInputFits(size: Int, limit: Int) {
    if (size > limit) throw CompactionFailure("预计输入 $size 个 token，可用上限为 $limit。请缩短内容、减少附件或选择更大窗口的模型。")
}

/** Recovery adds ephemeral text to the accepted request; never compact or persist that text. */
internal fun requireContextFits(request: LlmChatRequest) {
    val limit = request.preset.copy(reasoningLevel = request.reasoningLevel).usableContextInputLimit()
    requireInputFits(ContextProjection.project(request).tokens, limit)
}

class ContextCompactor(private val adapter: LlmAdapter) {
    /** One instance per send, including every tool continuation. No rejected prefix is purchased twice. */
    fun newRun(
        percent: Int,
        summaryPreset: ModelPreset?,
        onLog: suspend (RequestLogEntry) -> Unit,
        onProgress: (Boolean) -> Unit,
    ) = CompactionRun(adapter, percent, summaryPreset, onLog, onProgress)
}

class CompactionRun internal constructor(
    private val adapter: LlmAdapter,
    private val percent: Int,
    private val summaryPreset: ModelPreset?,
    private val onLog: suspend (RequestLogEntry) -> Unit,
    private val onProgress: (Boolean) -> Unit,
) {
    private var skippedThrough: String? = null

    /** AgentRunner's request hook: commit a successful or skipped marker before it changes model context.
     * A [CompactionFailure] instead carries any failure marker to the host's terminal handler. */
    suspend fun prepareRequest(
        request: LlmChatRequest,
        save: suspend (AgentMessage) -> Unit = {},
    ): AgentMessage? {
        val marker = prepare(request)
        currentCoroutineContext().ensureActive()
        if (marker != null) save(marker)
        currentCoroutineContext().ensureActive()
        return marker
    }

    /** Pending input is priced in full, but never sent to an auxiliary model or incorporated in the checkpoint. */
    suspend fun prepare(
        request: LlmChatRequest,
        pending: AgentMessage? = null,
        manual: Boolean = false,
        pendingTail: List<AgentMessage> = emptyList(),
    ): AgentMessage? =
        withContext(Dispatchers.Default) {
            require(pending == null || (!manual && pending.role == MessageRole.USER))
            require(pending != null || pendingTail.isEmpty())
            val history = request.messages
            val main = request.preset.copy(reasoningLevel = request.reasoningLevel)
            val limit = main.usableContextInputLimit()
            // The unsent tail is fixed input, not a candidate for archiving or summary background.
            fun input(messages: List<AgentMessage>) = request.copy(
                messages = if (pendingTail.isEmpty()) messages else messages + pendingTail,
            )
            // Cuts are synthetic histories, not extensions of an observed request.
            fun count(messages: List<AgentMessage>) = ContextTokens.estimate(input(messages))
            val all = if (pending == null) history else history + pending
            val before = ContextProjection.project(input(all)).tokens
            val trigger = ContextBudget.trigger(main, percent)
            fun checkFits(size: Int) = requireInputFits(size, limit)
            fun unchanged(): AgentMessage? {
                checkFits(before)
                return null
            }
            if (!manual && before <= trigger) return@withContext unchanged()
            val current = HistoryProjector.currentCheckpoint(history)
            val records = HistoryProjector.activeSlice(all, main).filter(HistoryProjector::isRecord)
            val range = CompactionRange(records, main, retainLatestWorkspaceImageBatch = !manual && pending == null,
                pendingTail = pendingTail, hasTools = request.tools.isNotEmpty())
            val fixed = count(range.pinned)
            val protectedCost = range.imageBatchStart?.let { count(range.pinned + records.drop(it)) } ?: fixed
            // Archiving a required image can free byte budget and admit optional images to the compacted request.
            if (range.imageBatchStart != null && protectedCost > limit && before <= limit) return@withContext unchanged()
            checkFits(protectedCost)
            val memoryRoom = if (before > limit && current != null) (before - count(records)).coerceAtLeast(0) else 0
            val claude = main.provider == ProviderType.ANTHROPIC && !main.model.contains("deepseek", true)
            var cut = if (manual) CompactionRange.Cut(range.priorEnd, 0)
                else range.select(limit - fixed - memoryRoom, claude && before > limit)
            fun lastArchived() = (cut.end - 1).let { if (it == range.user) it - 1 else it }
            if (lastArchived() < 0 || records[lastArchived()].id == skippedThrough) return@withContext unchanged()
            val raw = history.filter(HistoryProjector::isRecord)
            val positions = raw.withIndex().associate { it.value.id to it.index + 1 }
            val oldBoundary = current?.compaction?.archivedThrough ?: 0
            fun through(index: Int) = maxOf(oldBoundary, positions.getValue(records[index].id))
            val user = range.pinned.firstOrNull()
            val sameTurn = user != null && current != null && pending == null &&
                history.indexOfLast { it.id == user.id } < history.indexOfLast { it.id == current.id }
            val markerId = java.util.UUID.randomUUID().toString()
            var usage: TokenUsage? = null
            fun marker(record: CompactionRecord, text: String = "") = AgentMessage(
                id = markerId, role = MessageRole.CHECKPOINT, content = text, compaction = record,
                modelName = summaryPreset?.model, usage = usage, isError = record.error != null,
            )
            onProgress(true)
            try {
                val selected = summaryPreset?.takeIf { it.model.isNotBlank() }
                    ?: throw CompactionFailure("压缩模型已不可用。请点输入框下方的用量环，再点「更改模型」。")
                val writer = SummaryWriter(adapter, selected, request.conversationId) { log ->
                    log.usage?.let { usage = usage.plusUsage(it) }
                    onLog(log)
                }
                var covered = 0
                var turnStart = current?.compaction?.turnStart.takeIf { sameTurn }
                var summary = current?.content.orEmpty()
                var last: AgentMessage
                var after: Int
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val priorEnd = minOf(cut.end, range.priorEnd)
                    if (priorEnd > covered && user != null && pending == null) {
                        // A later edit may rewind to this question. Do not let its work enter the prior summary.
                        summary = writer.fold(turnStart?.content ?: summary, records.subList(covered, priorEnd))
                        turnStart = PrefixSummary(summary, through(priorEnd - 1))
                    }
                    val start = if (user == null || pending != null) covered else maxOf(covered, priorEnd)
                    val archived = records.subList(start, cut.end)
                    val retained = if (covered == 0) records.subList(cut.end, records.size - if (pending == null) 0 else 1) else emptyList()
                    summary = writer.fold(summary, archived, retained, range.pinned.mapTo(mutableSetOf()) { it.id })
                    currentCoroutineContext().ensureActive()
                    val end = through(lastArchived())
                    val pinned = user != null && cut.end > range.user
                    val plan = if (pinned) latestPlan(raw, end) else null
                    val record = CompactionRecord(before, 0, end, pinned, turnStart = turnStart, plan = plan)
                    last = marker(record, summary)
                    after = count(if (pending == null) history + last else history + last + pending)
                    if (after <= limit || before <= limit || manual || cut.retainedTokens == 0) break
                    val target = if (after - cut.retainedTokens <= trigger) minOf(limit, trigger) else limit
                    val smaller = range.select(cut.retainedTokens - (after - target), false)
                    if (smaller.end <= cut.end) break
                    covered = cut.end
                    cut = smaller
                }
                if (after >= before) {
                    checkFits(before)
                    skippedThrough = records[lastArchived()].id
                    marker(CompactionRecord(before, after, oldBoundary, skipped = true))
                } else {
                    checkFits(after)
                    skippedThrough = null
                    last.copy(compaction = checkNotNull(last.compaction).copy(after = after))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val reason = when (e) {
                    is CompactionFailure -> e.reason
                    is SummaryRequestException -> e.message ?: "摘要格式有误。"
                    is ProviderRequestException -> e.requestLog.statusCode?.let { "压缩服务返回错误（$it），请检查模型配置。" }
                        ?: "未收到压缩服务的完整响应，请检查连接。"
                    else -> "未能完成压缩，请检查模型配置和网络连接。"
                }
                val failure = marker(CompactionRecord(before, before, oldBoundary, error = reason))
                throw CompactionFailure(reason, failure)
            } finally {
                onProgress(false)
            }
        }

    private fun TokenUsage?.plusUsage(other: TokenUsage): TokenUsage {
        if (this == null) return other
        return TokenUsage(
            promptTokens = promptTokens + other.promptTokens,
            completionTokens = completionTokens + other.completionTokens,
            cachedPromptTokens = cachedPromptTokens?.let { first -> other.cachedPromptTokens?.plus(first) },
            reasoningTokens = reasoningTokens + other.reasoningTokens,
        )
    }

    /** The plan belongs to the current run. Replay the last valid receipt only if it was archived. */
    private fun latestPlan(raw: List<AgentMessage>, end: Int): String? {
        val question = raw.indexOfLast { it.startsModelTurn }
        if (question < 0) return null
        val receipts = ToolReceipts(raw.subList(question, raw.size))
        val i = raw.indexOfLast { it.toolName == TASK_PLAN_TOOL_NAME && it.toolStatus == ToolOutcomeStatus.SUCCEEDED && receipts.isAttached(it) }
        if (i !in (question + 1) until end) return null
        val receipt = raw[i].content
        val payload = runCatching { AgentJson.parseToJsonElement(receipt) as? JsonObject }.getOrNull() ?: return null
        return receipt.takeIf { TaskPlanTool.steps(payload) != null }
    }
}
