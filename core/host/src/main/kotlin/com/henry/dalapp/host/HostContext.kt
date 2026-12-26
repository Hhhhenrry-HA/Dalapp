package com.henry.dalapp.host

import com.henry.dalapp.agent.*
import kotlinx.serialization.Serializable

const val HOST_GROUP_CONTEXT = "groupContext"
const val HOST_GROUP_COMPACT = "groupCompact"

const val HOST_CONTEXT_ACTION = "context"
const val HOST_COMPACT_ACTION = "compact"
const val HOST_COMPACTION_POLICY = "compactionPolicy"

/** A policy never grants a provider. A named model without its exact grant is unavailable, not follow-chat. */
@Serializable
data class HostCompaction(
    val percent: Int = ContextBudget.DEFAULT_THRESHOLD,
    val modelId: String? = null,
    val grant: HostModelGrant? = null,
) {
    fun valid(): Boolean = ContextBudget.validThreshold(percent) == percent &&
        (if (modelId == null) grant == null else modelId.isNotBlank() && modelId.length <= 256 &&
            (grant == null || grant.serviceId.isNotBlank() && grant.serviceId.length <= 256 && grant.revision > 0))

    fun trigger(main: ModelPreset): Int? = if (percent == ContextBudget.OFF) null else ContextBudget.trigger(main, percent)
}

/** The server prices the full private transcript, not just the page loaded on the phone. */
@Serializable
data class HostContext(
    val estimate: Int?, val limit: Int, val trigger: Int?, val canCompact: Boolean,
    val lastInput: Int? = null, val reported: Boolean = false, val cache: ConversationCache? = null,
    val summary: String? = null, val compactions: Int = 0,
    val compaction: HostCompaction, val compactionAvailable: Boolean,
)

/** Idle group requests include the member's own work but no invented mention or draft. */
fun groupContextSnapshot(
    input: LlmChatRequest, policy: HostCompaction, available: Boolean, prelude: List<AgentMessage> = emptyList(),
): HostContext {
    val history = input.messages
    val usage = conversationUsage(history)
    val estimate = ContextProjection.project(if (prelude.isEmpty()) input else input.copy(messages = history + prelude))
    val markers = history.filter { it.compaction?.applied == true }
    val summary = markers.lastOrNull()?.content?.let { if (it.length > 64_000) it.take(64_000) + "…" else it }
    return HostContext(estimate.tokens, ContextBudget.inputLimit(input.preset), policy.trigger(input.preset),
        available && ContextBudget.canCompact(history, input.preset), usage.lastInput, estimate.source == InputSource.REPORTED,
        usage.cache, summary, markers.size, policy, available)
}

/** Shared by the hosted composer and the actual server admission. */
fun HostAssistant.effectiveReasoning(default: ReasoningLevel, supported: Boolean): ReasoningLevel =
    if (supported) reasoningLevel ?: default else ReasoningLevel.OFF
