package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.SKILL_SAVE_TOOL_NAME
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

class AssistantSkillTools(val read: (String) -> SkillDocument?, val write: AgentTool? = null) {
    init {
        require(write == null || write.definition.name == SKILL_SAVE_TOOL_NAME)
    }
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
    skills: AssistantSkillTools? = null,
    delivery: DeliverResponseConfig? = null,
    assistantTools: () -> List<AgentTool> = { emptyList() },
    serviceTools: () -> List<AgentTool> = { emptyList() },
    mcp: () -> List<AgentTool> = { emptyList() },
    shared: FileSpace? = null,
    turnAttachmentTool: com.henry.dalapp.agent.TurnAttachmentTool? = null,
): ToolRegistry {
    if (!preset.supportsTools) return ToolRegistry()
    val imageSnapshot = images.takeIf { preset.canReadWorkspaceImages }
    return ToolRegistry(buildList {
        addAll(when (workspace) {
            is AssistantToolWorkspace.Routed -> workspace.turn.createTools(memory, imageSnapshot, shared)
            is AssistantToolWorkspace.FilesOnly -> workspace.workspace.createTools(memory, imageSnapshot, shared, workspace.commands)
        })
        if (skills != null) {
            add(createReadSkillTool(skills.read))
            skills.write?.let { add(it) }
        }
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
