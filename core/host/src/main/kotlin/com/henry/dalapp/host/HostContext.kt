package com.henry.dalapp.host

import com.henry.dalapp.agent.*
import kotlinx.serialization.Serializable

const val HOST_GROUP_CONTEXT = "groupContext"
const val HOST_GROUP_COMPACT = "groupCompact"

const val HOST_CONTEXT_ACTION = "context"
const val HOST_COMPACT_ACTION = "compact"

/** The server prices the full private transcript, not just the page loaded on the phone. */
@Serializable
data class HostContext(
    val estimate: Int?, val limit: Int, val trigger: Int, val canCompact: Boolean,
    val lastInput: Int? = null, val reported: Boolean = false, val cache: ConversationCache? = null,
    val summary: String? = null, val compactions: Int = 0,
)

/** Idle group requests include the member's own work but no invented mention or draft. */
fun groupContextSnapshot(input: LlmChatRequest, threshold: Int): HostContext {
    val history = input.messages
    val usage = conversationUsage(history)
    val estimate = ContextProjection.project(input)
    val markers = history.filter { it.compaction?.applied == true }
    val summary = markers.lastOrNull()?.content?.let { if (it.length > 64_000) it.take(64_000) + "…" else it }
    return HostContext(estimate.tokens, ContextBudget.inputLimit(input.preset), ContextBudget.trigger(input.preset, threshold),
        ContextBudget.canCompact(history, input.preset), usage.lastInput, estimate.source == InputSource.REPORTED,
        usage.cache, summary, markers.size)
}

/** Shared by the hosted composer and the actual server admission. */
fun HostAssistant.effectiveReasoning(default: ReasoningLevel, supported: Boolean): ReasoningLevel =
    if (supported) reasoningLevel ?: default else ReasoningLevel.OFF
