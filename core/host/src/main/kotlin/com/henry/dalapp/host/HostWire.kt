package com.henry.dalapp.host

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ChatPreview
import com.henry.dalapp.agent.DelegationSource
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.GroupOutput
import com.henry.dalapp.agent.ProviderProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Sequential frames. Ping discovers the protocol; enrollment and proof never substitute for pairing. */
object HostWire {
    const val VERSION = 30
    const val MAX_CHAT_CHARS = 512 * 1024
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
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val phoneEdit: HostPhoneEdit? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val userGrant: Long? = null,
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
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val upload: HostUpload? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val attachments: List<HostAttachmentRef> = emptyList(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val workspace: HostWorkspaceRequest? = null,
    val task: HostTask? = null,
    val modelGrant: HostModelGrant? = null,
    val memory: MemoryPage? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val privateMemory: HostPrivateMemoryRequest? = null,
    val groupId: String = "",
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groupRef: HostGroupRef? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groupReplicaPage: HostGroupReplicaPage? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groupAttachment: HostGroupAttachmentAnswer? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groupReplicaCursor: HostGroupReplicaCursor? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val history: HostHistoryRequest? = null,
    val reasoningLevel: com.henry.dalapp.agent.ReasoningLevel? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val persona: HostPersonaUpdate? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val portrait: HostPortraitChunk? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val guestPortraits: List<HostGuestPortrait> = emptyList(),
    /** Configuration on sync; an expectation, never an override, on a chat admission. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val compaction: HostCompaction? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val defaultModel: HostDefaultModel? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val handoff: HostHandoffRef? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groupDelivery: DeliverResponseConfig? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val proof: ClientProof? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val clientGrant: ClientGrant? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val clientLogin: VpsLogin? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val project: HostProject? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val projectCall: com.henry.dalapp.env.ProjectCall? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val relay: com.henry.dalapp.env.RelayRoute? = null,
    /** Issuer management only: the link to save after the target committed its grant. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val familyLink: FamilyLink? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val ownerFrame: OwnerFrame? = null,
) {
    override fun toString() = "HostRequest(action=$action)"
}

/** Bind a new admission to the shared service shown at confirmation, even if a model ID is reused. */
@Serializable
data class HostModelGrant(val serviceId: String, val revision: Long)

const val HOST_DEFAULT_MODEL = "defaultModel"
const val HOST_SELECT_MODEL = "selectModel"

/** A creation preference, never permission to call a model. An empty choice clears the default. */
@Serializable
data class HostDefaultModel(val id: String = "", val grant: HostModelGrant? = null) {
    fun valid() = if (grant == null) id.isEmpty()
        else id.isNotBlank() && grant.serviceId.isNotBlank() && grant.revision > 0
}

/** A model edit must not write back another device's cached name, persona or approval mode. */
fun HostAssistant.selectModelRequest(modelId: String, grant: HostModelGrant) = HostRequest(
    HOST_SELECT_MODEL, assistantId = id, revision = revision + 1, modelId = modelId, modelGrant = grant,
)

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
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val upload: HostUploadReceipt? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val workspace: HostWorkspaceReply? = null,
    val tasks: List<HostTask> = emptyList(),
    val taskRuns: List<HostRun> = emptyList(),
    val run: HostRun? = null,
    val memory: MemoryPage? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val privateMemory: HostPrivateMemoryReply? = null,
    val revision: Long = 0,
    val context: HostContext? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val history: HostHistoryReply? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groupReplicaCursor: HostGroupReplicaCursor? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groupProgress: com.henry.dalapp.agent.GroupProgress? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groupAttachment: HostGroupAttachmentRequest? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val toolActivity: HostToolActivity? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val portrait: HostPortraitChunk? = null,
    /** Current private chat head only, paired with the active run in this same reply. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val planReceipt: AgentMessage? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val handoffImages: List<com.henry.dalapp.agent.MessageAttachment> = emptyList(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val localPairing: LocalPairing? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val desktopServices: DesktopServices? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val clientDirectory: ClientDirectoryView? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val clientChallenge: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val clientGrant: ClientGrant? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val restrictedClient: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val projects: List<HostProject>? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val projectResult: com.henry.dalapp.env.ProjectResult? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val relay: HostRelayStatus? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val familyLinkOffer: FamilyLinkOffer? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val familyLinks: List<FamilyLink>? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val familyTargets: List<FamilyLinkTarget>? = null,
    /** Reply to [HOST_COMMAND_TAIL] only. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val commandTail: com.henry.dalapp.env.CommandTail? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val ownerFrame: OwnerFrame? = null,
)

/** Live output of the command behind one tool step (itemId = the call's wire ID) of the active run.
 * A private-chat read; the host answers from the running turn's memory and NOT_FOUND once it ends. */
const val HOST_COMMAND_TAIL = "commandTail"

/** Live chat snapshot only. Never infer it from missing receipts or persist it with a run. */
@Serializable
data class HostToolActivity(val runId: String, val batchId: String, val runningCallIds: Set<String>)

@Serializable
data class HostAssistant(
    val id: String,
    val name: String,
    val modelId: String,
    val mode: ApprovalMode = ApprovalMode.ASK,
    val active: HostRun? = null,
    val identity: String = "",
    val soul: String = "",
    val revision: Long = 0,
    val pendingContinuations: Int = 0,
    val reasoningLevel: com.henry.dalapp.agent.ReasoningLevel? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val preview: ChatPreview? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val latestTask: HostTaskReceipt? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val expression: FriendExpression = FriendExpression(),
)

/** Terminal scheduled-run reference; startedAt is not a completion timestamp. */
@Serializable
data class HostTaskReceipt(val id: String, val taskId: String, val taskTitle: String, val status: String, val startedAt: Long)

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
    val compacting: Boolean = false,
    /** Publication policy at admission, never inferred from a reader's protocol version. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val sharesGroupProgress: Boolean = false,
)
