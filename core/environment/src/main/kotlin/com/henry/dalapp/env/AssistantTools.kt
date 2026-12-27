package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.GENERATE_SPEECH_TOOL
import com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME
import com.henry.dalapp.agent.ConversationHistorySource
import com.henry.dalapp.agent.ConversationHistoryTools
import com.henry.dalapp.agent.GroupTurn
import com.henry.dalapp.agent.UpdateProfileTool
import com.henry.dalapp.agent.groupConversation
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.HandoffDrawing
import com.henry.dalapp.agent.MediaPermission
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.SkillSaveTool
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.agent.TaskPlanTool
import com.henry.dalapp.agent.ToolRegistry
import com.henry.dalapp.agent.canReadWorkspaceImages
import com.henry.dalapp.agent.createDeliverResponseTools
import com.henry.dalapp.agent.createReadSkillTool
import com.henry.dalapp.agent.replyTools

/** The origin is established at admission. A history item cannot turn a job into an owner request. */
sealed interface AssistantEntry {
    data object Private : AssistantEntry
    data object Replacement : AssistantEntry
    data object FollowUp : AssistantEntry
    data class Group(val turn: GroupTurn) : AssistantEntry
    data object Scheduled : AssistantEntry
    data class Delegated(val canReturnImages: Boolean) : AssistantEntry {
        /** Report the reason from the final tool list after the recipient's media permissions apply. */
        fun drawing(preset: ModelPreset, profile: ResidentProfile, tools: List<ToolDefinition>) = when {
            !canReturnImages -> HandoffDrawing.NO_CHANNEL
            !preset.supportsTools -> HandoffDrawing.NO_TOOLS
            profile.expression.images == MediaPermission.DENY -> HandoffDrawing.DENIED
            tools.none { it.name == IMAGE_GENERATE_TOOL_NAME } -> HandoffDrawing.NO_SERVICE
            else -> HandoffDrawing.NEW_IMAGES
        }
    }

    val interactive get() = this == Private || this == Replacement || this is Group
    val workProducts get() = this !is Delegated

    /** A delegated instruction conveys no permission to supply another conversation as visual input. */
    fun imageReferences(read: () -> List<MessageAttachment>): (() -> List<MessageAttachment>)? =
        if (this is Delegated) null else read

    fun offersService(name: String): Boolean = when (name) {
        IMAGE_GENERATE_TOOL_NAME -> this !is Delegated || canReturnImages
        GENERATE_SPEECH_TOOL -> this !is Delegated
        else -> true
    }
}

/** Only a receipt in the main journal can own an independent follow-up. */
fun AssistantEntry.conversationTools(
    history: ConversationHistorySource,
    profile: UpdateProfileTool,
    skillSave: SkillSaveTool,
    schedules: () -> List<AgentTool>,
    ownerTools: () -> List<AgentTool> = { emptyList() },
    privateTools: () -> List<AgentTool>,
): List<AgentTool> = buildList {
    val entry = this@conversationTools
    if (entry is AssistantEntry.Delegated) return@buildList
    val group = (entry as? AssistantEntry.Group)?.turn
    if (entry.interactive && group?.addressedByOwner != false) {
        add(profile)
        add(skillSave)
        addAll(schedules())
        addAll(ownerTools())
    }
    addAll(ConversationHistoryTools(history, group?.input?.thread?.id?.let(::groupConversation),
        group?.addressedByOwner == true).tools())
    if (entry == AssistantEntry.Private || entry == AssistantEntry.FollowUp) addAll(privateTools())
}

/**
 * Assemble the tools for one model request or run. No capabilities are loaded for a text-only model.
 * The caller owns authorization, capability lifetimes and MCP discovery. Supply delivery only when
 * the request also contains the matching system instructions and prelude, including in estimates.
 */
fun assembleAssistantTools(
    preset: ModelPreset,
    workspace: TurnWorkspaces,
    memory: FileSpace? = null,
    images: ImageSnapshot? = null,
    readSkill: ((String) -> SkillDocument?)? = null,
    delivery: DeliverResponseConfig? = null,
    assistantTools: () -> List<AgentTool> = { emptyList() },
    serviceTools: () -> List<AgentTool> = { emptyList() },
    mcp: () -> List<AgentTool> = { emptyList() },
    shared: FileSpace? = null,
    turnAttachmentTool: com.henry.dalapp.agent.TurnAttachmentTool? = null,
    entry: AssistantEntry,
    taskReport: AgentTool? = null,
    preview: SlidePreview? = null,
    groupFile: GroupFileSnapshot? = null,
): ToolRegistry {
    val group = (entry as? AssistantEntry.Group)?.turn
    if (!preset.supportsTools) return ToolRegistry(group = group)
    val imageSnapshot = images.takeIf { preset.canReadWorkspaceImages }
    return ToolRegistry(buildList {
        val renderer = preview.takeIf { preset.canReadWorkspaceImages }
        addAll(workspace.createTools(memory, imageSnapshot, shared))
        if (entry.workProducts) addAll(workspace.homeTools(turnAttachmentTool, renderer, groupFile))
        if (readSkill != null) add(createReadSkillTool(readSkill))
        addAll(assistantTools())
        when {
            group != null -> addAll(group.replyTools())
            delivery != null && DeliverResponseProtocol.isActive(delivery, preset) -> addAll(createDeliverResponseTools(delivery))
        }
        serviceTools().filterTo(this) { entry.offersService(it.definition.name) }
        addAll(mcp())
        if (entry.workProducts) turnAttachmentTool?.let(::add)
        add(TaskPlanTool)
        if (entry == AssistantEntry.Scheduled && taskReport != null) add(taskReport)
    }, returnsHandoffImages = entry is AssistantEntry.Delegated && entry.canReturnImages, group = group)
}
