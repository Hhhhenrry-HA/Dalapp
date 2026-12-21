package com.henry.dalapp.host

import com.henry.dalapp.agent.ReasoningLevel
import kotlinx.serialization.Serializable

const val HOST_CONTEXT_ACTION = "context"
const val HOST_COMPACT_ACTION = "compact"

/** Server estimate before adding the unsent phone draft; not a provider-measured count. */
@Serializable
data class HostContext(val estimate: Int?, val limit: Int, val trigger: Int, val canCompact: Boolean)

/** Shared by the hosted composer and the actual server admission. */
fun HostAssistant.effectiveReasoning(default: ReasoningLevel, supported: Boolean): ReasoningLevel =
    if (supported) reasoningLevel ?: default else ReasoningLevel.OFF
