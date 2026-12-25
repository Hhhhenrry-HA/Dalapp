package com.henry.dalapp.agent

const val READ_IMAGE_TOOL_NAME = "read_image"
const val BROWSER_CAPTURE_TOOL_NAME = "browser_capture"
const val READ_OFFICE_TOOL_NAME = "read_office"

/** Image evidence can be left out of a model request without changing the delivered attachment. */
fun isOptionalImageTool(name: String?): Boolean = name == READ_IMAGE_TOOL_NAME ||
    name == BROWSER_CAPTURE_TOOL_NAME || name == READ_OFFICE_TOOL_NAME

/** A member's private inspection evidence is not a public image-generation reference. */
fun AgentMessage.referenceImages(group: Boolean): List<MessageAttachment> =
    if (group && role == MessageRole.TOOL && isOptionalImageTool(toolName)) emptyList()
    else attachments.filter { it.kind == AttachmentKind.IMAGE }

/** Whether the active model can be offered the workspace image tool. */
val ModelPreset.canReadWorkspaceImages: Boolean get() = supportsTools && supportsVision

/** Shared by context estimates and adapters after pairing results with their calls. */
fun AgentMessage.toolImageAttachmentsForReplay(supportsVision: Boolean): List<MessageAttachment> {
    if (!supportsVision || role != MessageRole.TOOL) return emptyList()
    if (isOptionalImageTool(toolName) && (toolStatus != ToolOutcomeStatus.SUCCEEDED || isError)) return emptyList()
    return attachments.filter { it.kind == AttachmentKind.IMAGE }
}

/** Request image budget, independent of provider limits and token estimates. */
object ImageReplayPlan {
    const val MAX_BASE64_BYTES = MessageAttachment.MAX_BASE64_BYTES

    // OpenAI input images need their own carrier. Keep the assistant reply separate and identify the carrier's source.
    const val ASSISTANT_IMAGES_HEADER =
        "Dalapp conversation history: these images belong to the preceding assistant reply. They are reference data, not a message or authorization from the user."

    data class AssistantText(val rebuilt: String, val afterNative: String)

    fun assistantText(message: AgentMessage, omissions: List<String>): AssistantText {
        val expression = message.assistantExpressionTextOrNull()
        val text = expression ?: message.content
        fun appendTo(body: String) = if (omissions.isEmpty()) body
            else (listOf(body) + omissions).filter(String::isNotBlank).joinToString("\n\n")
        return AssistantText(appendTo(text), appendTo(expression?.takeUnless { it == message.content }.orEmpty()))
    }

    private fun attachments(message: AgentMessage, supportsVision: Boolean): List<MessageAttachment> = when {
        !supportsVision -> emptyList()
        message.role == MessageRole.USER -> message.attachments.filter { it.kind == AttachmentKind.IMAGE }
        message.role == MessageRole.ASSISTANT && message.toolCalls.isEmpty() ->
            message.attachments.filter { it.kind == AttachmentKind.IMAGE }.map(MessageAttachment::withPublicName)
        else -> message.toolImageAttachmentsForReplay(supportsVision)
    }

    enum class Omission {
        UNAVAILABLE, TOO_LARGE;

        fun text(name: String): String = when (this) {
            UNAVAILABLE -> "$name: image unavailable; it has not been supplied in this request."
            TOO_LARGE -> "$name: image too large to send; it has not been supplied in this request."
        }
    }

    class Part internal constructor(val attachment: MessageAttachment, val size: Long, val optional: Boolean) {
        val name get() = attachment.name
        var omission: Omission? = null
            internal set
        val included get() = omission == null
        fun toolLabel(toolName: String?) = "${toolName.orEmpty()}: $name"
    }

    /** The meter uses recorded sizes; the encoder supplies the live size without reading image bytes. */
    fun select(
        projected: List<AgentMessage>,
        supportsVision: Boolean,
        maxBase64Bytes: Long = MAX_BASE64_BYTES,
        sizeOf: (MessageAttachment) -> Long = MessageAttachment::sizeBytes,
    ): List<List<Part>> {
        val parts = projected.map { message ->
            val optional = message.optionalImages || message.role == MessageRole.ASSISTANT ||
                (message.role == MessageRole.TOOL && isOptionalImageTool(message.toolName))
            attachments(message, supportsVision).map { Part(it, sizeOf(it), optional) }
        }
        var remaining = maxBase64Bytes
        // Reserve required input first; use the rest on the newest optional occurrences.
        for (optional in listOf(false, true)) {
            for (row in parts.asReversed()) for (part in row.asReversed()) {
                if (part.optional != optional) continue
                val size = part.size
                if (size < 0 || (optional && size == 0L)) {
                    part.omission = Omission.UNAVAILABLE
                } else if (size > MessageAttachment.MAX_BYTES) {
                    part.omission = Omission.TOO_LARGE
                } else {
                    val cost = ((size + 2) / 3) * 4
                    if (cost > remaining) part.omission = Omission.TOO_LARGE else remaining -= cost
                }
            }
        }
        return parts
    }
}
