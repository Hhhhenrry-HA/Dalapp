package com.henry.dalapp.agent

import kotlinx.serialization.json.*
import java.util.Base64

private const val READ_BYTES = 4096

/** This tool only knows the attachments selected for the current input. Callers supply the bounded byte reader. */
class TurnAttachmentTool(
    private val files: List<MessageAttachment>,
    private val read: suspend (MessageAttachment, Long, Int) -> ByteArray?,
) : AgentTool {
    override val definition: ToolDefinition get() = schema
    override fun supportsParallelExecution(arguments: JsonObject): Boolean = true

    companion object {
        val schema = ToolDefinition(TURN_ATTACHMENT_TOOL_NAME, """
            Lists this turn's file attachments or reads a byte range from one attachment.
            With no id, returns files with id, name, mime, and size in bytes.
            With an id, returns data in the requested encoding, nextOffset, and eof. A result with ok=false includes an error.
        """.trimIndent(), buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonObject("properties") {
                putJsonObject("id") {
                    put("type", "string")
                    put("description", "Attachment id from the list. Omit to list attachments for this turn.")
                }
                putJsonObject("offset") {
                    put("type", "integer")
                    put("minimum", 0)
                    put("description", "Starting byte offset. Defaults to 0.")
                }
                putJsonObject("encoding") {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive("base64"), JsonPrimitive("utf8"))))
                    put("description", "Output encoding. Defaults to base64. Each call reads up to $READ_BYTES bytes; UTF-8 ranges may split characters.")
                }
            }
        })
    }

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        val id = (arguments["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (id == null && arguments.isEmpty()) return outcome(true) {
            putJsonArray("files") {
                for (file in files) addJsonObject {
                    put("id", file.id)
                    put("name", file.name)
                    put("mime", file.mimeType)
                    put("size", file.sizeBytes)
                }
            }
        }
        val file = files.singleOrNull { it.id == id } ?: return failure("Attachment not found for this turn.")
        val offset = if ("offset" in arguments) (arguments["offset"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull else 0L
        if (offset == null || offset !in 0..file.sizeBytes) return failure("offset is outside the file.")
        val encoding = if ("encoding" in arguments) (arguments["encoding"] as? JsonPrimitive)?.takeIf { it.isString }?.content else "base64"
        if (encoding != "base64" && encoding != "utf8") return failure("Unknown encoding.")
        val size = minOf(READ_BYTES.toLong(), file.sizeBytes - offset).toInt()
        val data = read(file, offset, size)?.takeIf { it.size == size } ?: return failure("Attachment is unavailable.")
        return outcome(true) {
            put("data", if (encoding == "base64") Base64.getEncoder().encodeToString(data) else data.decodeToString())
            put("nextOffset", offset + size)
            put("eof", offset + size == file.sizeBytes)
        }
    }

    /** Preserve the pairing and outcome; only the in-memory feedback can carry turn-local file bytes. */
    internal fun durableReceipt(message: AgentMessage) = message.copy(content = buildJsonObject {
        put("ok", message.toolStatus == ToolOutcomeStatus.SUCCEEDED)
        put("retained", false)
    }.toString())
}

private fun failure(message: String) = outcome(false) { put("error", message) }
private fun outcome(ok: Boolean, fields: JsonObjectBuilder.() -> Unit) = ToolExecutionResult(
    if (ok) ToolOutcomeStatus.SUCCEEDED else ToolOutcomeStatus.FAILED,
    buildJsonObject { put("ok", ok); fields() }.toString(),
)
