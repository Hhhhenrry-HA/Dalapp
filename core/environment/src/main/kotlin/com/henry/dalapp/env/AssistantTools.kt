package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.ConversationHistorySource
import com.henry.dalapp.agent.ConversationHistoryTools
import com.henry.dalapp.agent.GroupTurn
import com.henry.dalapp.agent.UpdateProfileTool
import com.henry.dalapp.agent.groupConversation
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.SkillSaveTool
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.agent.TaskPlanTool
import com.henry.dalapp.agent.ToolRegistry
import com.henry.dalapp.agent.canReadWorkspaceImages
import com.henry.dalapp.agent.createDeliverResponseTools
import com.henry.dalapp.agent.createReadSkillTool

sealed interface AssistantToolWorkspace {
    data class Routed(val turn: TurnWorkspaces) : AssistantToolWorkspace
    data class FilesOnly(val workspace: WorkspacePort, val commands: CommandSession? = null) : AssistantToolWorkspace
}

/** The same assistant works in both windows. Only the way it contacts peers changes. */
fun conversationTools(
    history: ConversationHistorySource,
    profile: UpdateProfileTool,
    skillSave: SkillSaveTool,
    schedules: List<AgentTool>,
    group: GroupTurn?,
    interactive: Boolean,
    ownerTools: () -> List<AgentTool> = { emptyList() },
    regenerating: Boolean = false,
    privateTools: () -> List<AgentTool>,
): List<AgentTool> = buildList {
    if (interactive && group?.addressedByOwner != false) {
        add(profile)
        add(skillSave)
        addAll(schedules)
        addAll(ownerTools())
    }
    addAll(ConversationHistoryTools(history, group?.input?.thread?.id?.let(::groupConversation),
        group?.addressedByOwner == true).tools())
    // Only a main-history receipt can own an independent follow-up, never a replacement candidate.
    if (group != null) add(group.tool()) else if (!regenerating) addAll(privateTools())
}

/**
 * Assemble the tools for one model request or run. No capabilities are loaded for a text-only model.
 * The caller owns authorization, capability lifetimes and MCP discovery. Supply delivery only when
 * the request also contains the matching system instructions and prelude, including in estimates.
 */
fun assembleAssistantTools(
    preset: ModelPreset,
    workspace: AssistantToolWorkspace,
    memory: FileSpace? = null,
    images: ImageSnapshot? = null,
    readSkill: ((String) -> SkillDocument?)? = null,
    delivery: DeliverResponseConfig? = null,
    assistantTools: () -> List<AgentTool> = { emptyList() },
    serviceTools: () -> List<AgentTool> = { emptyList() },
    mcp: () -> List<AgentTool> = { emptyList() },
    shared: FileSpace? = null,
    turnAttachmentTool: com.henry.dalapp.agent.TurnAttachmentTool? = null,
    workProducts: Boolean = true,
    preview: SlidePreview? = null,
    groupFile: GroupFileSnapshot? = null,
): ToolRegistry {
    if (!preset.supportsTools) return ToolRegistry()
    val imageSnapshot = images.takeIf { preset.canReadWorkspaceImages }
    return ToolRegistry(buildList {
        val renderer = preview.takeIf { preset.canReadWorkspaceImages }
        when (workspace) {
            is AssistantToolWorkspace.Routed -> {
                addAll(workspace.turn.createTools(memory, imageSnapshot, shared))
                if (workProducts) addAll(workspace.turn.homeTools(turnAttachmentTool, renderer, groupFile))
            }
            is AssistantToolWorkspace.FilesOnly -> {
                val run = RunFiles(workspace.workspace.files)
                addAll(workspace.workspace.toolsForRun(run, memory, imageSnapshot, shared, workspace.commands))
                if (workProducts) addAll(WorkProductTools(
                    workspace.workspace, workspace.commands, turnAttachmentTool, renderer, run, groupFile,
                ).tools())
            }
        }
        if (readSkill != null) add(createReadSkillTool(readSkill))
        addAll(assistantTools())
        if (delivery != null && DeliverResponseProtocol.isActive(delivery, preset)) {
            addAll(createDeliverResponseTools(delivery))
        }
        addAll(serviceTools())
        addAll(mcp())
        turnAttachmentTool?.let(::add)
        add(TaskPlanTool)
    })
}
