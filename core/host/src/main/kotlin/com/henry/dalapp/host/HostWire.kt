package com.henry.dalapp.host

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ProviderProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One request and one response per authenticated SSH exec. Only ping is public. */
object HostWire {
    val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
}

@Serializable
data class HostRequest(
    val action: String,
    val serverId: String = "",
    val token: String = "",
    val assistantId: String = "",
    val runId: String = "",
    val text: String = "",
    val name: String = "",
    val identity: String = "",
    val soul: String = "",
    val modelId: String = "",
    val mode: ApprovalMode = ApprovalMode.ASK,
    val approvalId: String = "",
    val approved: Boolean = false,
    val itemId: String = "",
    val revision: Long = 0,
    val provider: ProviderProfile? = null,
    val issuer: String = "",
) {
    override fun toString() = "HostRequest(action=$action)"
}

@Serializable
data class HostReply(
    val ok: Boolean,
    val error: String = "",
    val serverId: String = "",
    val version: Int = 1,
    val protocols: List<String> = emptyList(),
    val assistants: List<HostAssistant> = emptyList(),
    val messages: List<AgentMessage> = emptyList(),
    val run: HostRun? = null,
    val revision: Long = 0,
)

@Serializable
data class HostAssistant(
    val id: String,
    val name: String,
    val modelId: String,
    val mode: ApprovalMode = ApprovalMode.ASK,
    val active: HostRun? = null,
    val identity: String = "",
    val soul: String = "",
)

@Serializable
data class HostRun(
    val id: String,
    val status: String,
    val detail: String = "",
    val approvalId: String = "",
    val preview: String = "",
    val issuer: String = "",
    val done: Int = 0,
    val total: Int = 0,
)
