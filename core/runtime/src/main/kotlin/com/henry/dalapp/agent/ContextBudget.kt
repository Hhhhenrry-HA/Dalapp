package com.henry.dalapp.agent

/** Input shares the model window with the configured maximum reply. */
object ContextBudget {
    const val DEFAULT_THRESHOLD = -1
    const val OFF = 0
    val thresholds = listOf(DEFAULT_THRESHOLD, 70, 80, 90)
    fun validThreshold(value: Int) = if (value in thresholds || value == OFF) value else DEFAULT_THRESHOLD

    /** The manual compactor can archive only records before the most recent model turn. */
    fun canCompact(history: List<AgentMessage>, preset: ModelPreset): Boolean {
        val records = HistoryProjector.activeSlice(history, preset).filter(HistoryProjector::isRecord)
        return CompactionRange(records, preset).priorEnd > 0
    }

    fun inputLimit(preset: ModelPreset): Int = (preset.contextLength.coerceAtLeast(0) - preset.outputReserve()).coerceAtLeast(0)

    fun trigger(preset: ModelPreset, percent: Int): Int {
        val window = preset.contextLength.toLong()
        val threshold = when (val policy = validThreshold(percent)) {
            OFF -> return Int.MAX_VALUE
            DEFAULT_THRESHOLD -> window * 228_000 / 256_000
            else -> window * policy / 100
        }
        return minOf(inputLimit(preset), threshold.toInt())
    }
}

/** Only whole batches fit. The latest question is paid for in the fixed part of the request. */
internal class CompactionRange(
    private val records: List<AgentMessage>,
    private val preset: ModelPreset,
    retainLatestWorkspaceImageBatch: Boolean = false,
    private val pendingTail: List<AgentMessage> = emptyList(),
    private val hasTools: Boolean = preset.supportsTools,
) {
    val user = records.indexOfLast { it.startsModelTurn }
    val priorEnd = if (user < 0) records.size else user
    val pinned = listOfNotNull(records.getOrNull(user))
    // Summarizing the latest unseen image evidence would discard its pixels before model replay.
    val imageBatchStart = if (retainLatestWorkspaceImageBatch && preset.supportsVision) latestImageEvidenceBatch() else null

    private fun latestImageEvidenceBatch(): Int? {
        val receipts = ToolReceipts(records)
        val batch = records.indexOfLast { it.id == receipts.latestBatchId }
        if (batch <= user) return null
        val assistant = records.getOrNull(batch) ?: return null
        return batch.takeIf {
            assistant.toolCalls.any { call ->
                isOptionalImageTool(call.name) && receipts[assistant.id][call.id]
                    ?.copy(toolName = call.name)?.toolImageAttachmentsForReplay(supportsVision = true)?.isNotEmpty() == true
            }
        }
    }
    // Use one image plan to rank whole batches; the compactor re-estimates the actual cut before committing it.
    private val costs by lazy {
        val replay = records.map { HistoryProjector.afterPrefixChange(it, preset) }
        val batches = HistoryProjector.projectForModel(replay + pendingTail, preset)
        val prices = ContextTokens.replayCosts(batches, preset, hasTools)
        val costs = IntArray(records.size)
        val indices = records.withIndex().associate { it.value.id to it.index }
        var batch: Int? = null
        for ((index, message) in batches.withIndex()) {
            if (message.role != MessageRole.TOOL) batch = indices[message.id]
            val slot = batch ?: continue // The pending tail consumes image budget but cannot be retained or archived.
            costs[slot] = (costs[slot].toLong() + prices[index]).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        costs
    }

    data class Cut(val end: Int, val retainedTokens: Int)

    fun select(available: Int, requireArchive: Boolean): Cut {
        val cap = minOf(available.coerceAtLeast(0), (ContextBudget.inputLimit(preset) * 15L / 100).toInt())
        val required = if (requireArchive) costs.indices.firstOrNull { it != user && costs[it] > 0 } ?: -1 else -1
        var end = imageBatchStart ?: records.size
        var retained = (end until records.size).sumOf { costs[it].toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        while (end > 0) {
            var start = end - 1
            while (start > 0 && records[start].role == MessageRole.TOOL && records[start - 1].role != MessageRole.USER) start--
            // The approval pair and preceding read pair form one local prelude, even on a later cut.
            if (DeliverResponseProtocol.matchPreludeAt(records, start - 2) != null) start -= 2
            if (start <= required) break
            if (start != user) {
                val cost = (start until end).sumOf { costs[it].toLong() }
                if (cost > cap - retained) break
                retained += cost.toInt()
            }
            end = start
        }
        return Cut(end, retained)
    }
}
