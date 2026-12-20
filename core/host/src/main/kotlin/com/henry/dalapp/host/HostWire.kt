package com.henry.dalapp.host

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.DelegationSource
import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupOutput
import com.henry.dalapp.agent.ProviderProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Sequential request/reply frames per SSH exec. Only ping is public. */
object HostWire {
    const val VERSION = 6
    // Reserve room in the SSH frame for admission metadata and credentials.
    const val MAX_GROUP_INPUT_BYTES = 3 * 1024 * 1024
    const val MAX_WAIT_MILLIS = 12_000
    val json = Json { encodeDefaults = true }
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
    val delegationSource: DelegationSource? = null,
    val delegationTitle: String = "",
    val version: Int = HostWire.VERSION,
    // Exclusive message cursors; neither means the most recent page.
    val after: Long? = null,
    val before: Long? = null,
    val changeToken: String = "",
    val waitMillis: Int = 0,
    val download: HostFileRequest? = null,
    val task: HostTask? = null,
    val commands: HostCommands? = null,
    val modelGrant: HostModelGrant? = null,
    val memory: MemoryPage? = null,
    val group: GroupInput? = null,
    val groupId: String = "",
) {
    override fun toString() = "HostRequest(action=$action)"
}

/** Bind a new admission to the shared service shown at confirmation, even if a model ID is reused. */
@Serializable
data class HostModelGrant(val serviceId: String, val revision: Long)

@Serializable
data class HostReply(
    val ok: Boolean,
    val error: String = "",
    val serverId: String = "",
    val version: Int = HostWire.VERSION,
    val protocols: List<String> = emptyList(),
    val assistants: List<HostAssistant> = emptyList(),
    val messages: List<AgentMessage> = emptyList(),
    val firstSequence: Long = 0,
    val lastSequence: Long = 0,
    val hasEarlier: Boolean = false,
    val hasLater: Boolean = false,
    val changeToken: String = "",
    val draft: AgentMessage? = null,
    val file: HostFileChunk? = null,
    val tasks: List<HostTask> = emptyList(),
    val taskRuns: List<HostRun> = emptyList(),
    val run: HostRun? = null,
    val memory: MemoryPage? = null,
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
    val commands: HostCommands = HostCommands(),
    val revision: Long = 0,
    val pendingContinuations: Int = 0,
)

@Serializable
enum class CommandScope { OFF, WORKSPACE, ACCOUNT }

/** A grant belongs to one assistant. Neither its model nor general tool mode can grant command execution. */
@Serializable
data class HostCommands(
    val scope: CommandScope = CommandScope.OFF,
    val approval: ApprovalMode = ApprovalMode.ASK,
    val revision: Long = 0,
)

@Serializable
data class HostRun(
    val id: String,
    val status: String,
    val detail: String = "",
    val approvalId: String = "",
    val preview: String = "",
    val approvalCall: com.henry.dalapp.agent.ToolCall? = null,
    val issuer: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val taskId: String = "",
    val taskTitle: String = "",
    val startedAt: Long = 0,
    val delegationTitle: String = "",
    val groupId: String = "",
    val groupOutput: GroupOutput? = null,
)
