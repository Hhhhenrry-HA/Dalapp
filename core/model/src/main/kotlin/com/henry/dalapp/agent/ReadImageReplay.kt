package com.henry.dalapp.agent

const val READ_IMAGE_TOOL_NAME = "read_image"

/** Whether the active model can be offered the workspace image tool. */
val ModelPreset.canReadWorkspaceImages: Boolean get() = supportsTools && supportsVision

/** Shared by context estimates and adapters after pairing results with their calls. */
fun AgentMessage.toolImageAttachmentsForReplay(supportsVision: Boolean): List<MessageAttachment> {
    if (!supportsVision || role != MessageRole.TOOL) return emptyList()
    if (toolName == READ_IMAGE_TOOL_NAME && (toolStatus != ToolOutcomeStatus.SUCCEEDED || isError)) return emptyList()
    return attachments.filter { it.kind == AttachmentKind.IMAGE }
}
