package com.henry.dalapp.host

import com.henry.dalapp.agent.ConversationCache
import com.henry.dalapp.agent.ReasoningLevel
import kotlinx.serialization.Serializable

const val HOST_CONTEXT_ACTION = "context"
const val HOST_COMPACT_ACTION = "compact"

/** The server prices the full private transcript, not just the page loaded on the phone. */
@Serializable
data class HostContext(
    val estimate: Int?, val limit: Int, val trigger: Int, val canCompact: Boolean,
    val lastInput: Int? = null, val reported: Boolean = false, val cache: ConversationCache? = null,
)

/** Shared by the hosted composer and the actual server admission. */
fun HostAssistant.effectiveReasoning(default: ReasoningLevel, supported: Boolean): ReasoningLevel =
    if (supported) reasoningLevel ?: default else ReasoningLevel.OFF
