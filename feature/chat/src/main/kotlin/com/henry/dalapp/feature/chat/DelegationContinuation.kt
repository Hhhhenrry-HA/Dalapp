package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.storage.Delegation

/** Only in-process mail may resume work. Durable receipts and history markers are not runnable. */
internal data class DelegationContinuation(val originalQuestionId: String, val execution: DelegationExecution)

/** The originating turn's route and privileges, never stored with the transcript. */
internal data class DelegationExecution(
    val main: ModelPreset,
    val summary: ModelPreset?,
    val reasoning: ReasoningLevel,
    val approval: ApprovalMode,
    val workspace: EnvironmentStatus,
    val ssh: List<SshEnvironmentConfig>,
    val mcp: List<McpServerConfig>,
    val webSearch: WebSearchConfig,
    val imageGen: ImageGenConfig,
    val speech: com.henry.dalapp.speech.TtsConfig? = null,
)

internal fun settledDelegations(ids: Set<String>, receipts: Map<String, Delegation>): List<Delegation>? {
    return ids.map { id -> receipts[id]?.takeUnless { it.status.active } ?: return null }
}
