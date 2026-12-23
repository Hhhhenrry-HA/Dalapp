package com.henry.dalapp.agent

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.Base64

private const val READ_BYTES = 4096

class GroupAttachmentDeclined : Exception()

/** Per-turn handles only. The host resolves public event selectors and owns all byte access. */
class TurnAttachmentTool(
    files: List<MessageAttachment>,
    private val loadGroupFile: (suspend (String, Int) -> MessageAttachment?)? = null,
    private val read: suspend (MessageAttachment, Long, Int) -> ByteArray?,
) : AgentTool {
    private val loadLock = Mutex()
    private val resolved = mutableMapOf<Pair<String, Int>, MessageAttachment>()
    private val declined = mutableSetOf<Pair<String, Int>>()
    @Volatile private var files = files.toList()
    override val definition: ToolDefinition get() = if (loadGroupFile == null) schema else groupSchema
    override fun supportsParallelExecution(arguments: JsonObject) = "message_id" !in arguments && "index" !in arguments

    companion object {
        val schema = definition(false)
        private val groupSchema = definition(true)

        private fun definition(group: Boolean) = ToolDefinition(TURN_ATTACHMENT_TOOL_NAME, buildString {
            appendLine("With no arguments, lists this turn's attachments as files with id, name, mime, and size in bytes.")
            if (group) {
                appendLine("With message_id and index alone, loads one public file from this group for this turn. Returns file with the same fields. Use its id here to read bytes or with $IMPORT_ATTACHMENT_TOOL_NAME to make a working copy.")
            }
            append("With id, returns data in the requested encoding, nextOffset, and eof. A result with ok=false includes an error.")
        }, buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonObject("properties") {
                if (group) {
                    putJsonObject("message_id") {
                        put("type", "string")
                        put("description", "The public message's id in this group, or its message_id from history.")
                    }
                    putJsonObject("index") {
                        put("type", "integer"); put("minimum", 1)
                        put("description", "Position in that message's files array, starting at 1.")
                    }
                }
                putJsonObject("id") {
                    put("type", "string")
                    put("description", "Attachment id returned by this tool.")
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

    /** Same authorization as a ranged read. No source path or file bytes cross into the tool receipt. */
    fun source(id: String): MessageAttachment? = files.singleOrNull { it.id == id }

    suspend fun workingCopy(id: String): ByteArray {
        val file = requireNotNull(source(id)) { "Attachment not found for this turn." }
        require(file.sizeBytes in 0..MessageAttachment.MAX_BYTES)
        val bytes = ByteArray(file.sizeBytes.toInt())
        var offset = 0
        do {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val size = minOf(256 * 1024, bytes.size - offset)
            val part = read(file, offset.toLong(), size)
            if (part == null || part.size != size) throw java.io.IOException("Attachment is unavailable.")
            part.copyInto(bytes, offset)
            offset += size
        } while (offset < bytes.size)
        return bytes
    }

    private fun metadata(file: MessageAttachment) = buildJsonObject {
        put("id", file.id)
        put("name", file.name)
        put("mime", file.mimeType)
        put("size", file.sizeBytes)
    }

    private suspend fun load(arguments: JsonObject): ToolExecutionResult {
        val loader = loadGroupFile ?: return failure("Attachment not found for this turn.")
        val message = (arguments["message_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val index = (arguments["index"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        if (message.isNullOrBlank() || index == null || index < 1 || arguments.size != 2) {
            return failure("Use message_id and a 1-based index together, without other arguments.")
        }
        val key = message to index
        return loadLock.withLock {
            val refusal = "The user declined this file upload."
            if (key in declined) return failure(refusal)
            val file = resolved[key] ?: try {
                val item = loader(message, index) ?: return failure("Group file is unavailable.")
                if (files.none { it.id == item.id }) files = files + item
                else if (source(item.id) != item) return failure("Attachment id is already in use.")
                resolved[key] = item
                item
            } catch (_: GroupAttachmentDeclined) {
                declined += key
                return failure(refusal)
            }
            outcome(true) { put("file", metadata(file)) }
        }
    }

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        if (arguments.isEmpty()) return outcome(true) { put("files", JsonArray(files.map(::metadata))) }
        if ("message_id" in arguments || "index" in arguments) return load(arguments)
        if (arguments.keys.any { it !in setOf("id", "offset", "encoding") }) return failure("Unexpected attachment field.")
        val id = (arguments["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val file = id?.let(::source) ?: return failure("Attachment not found for this turn.")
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
    internal fun durableReceipt(message: AgentMessage) = message.copy(privateToTurn = false, content = buildJsonObject {
        put("ok", message.toolStatus == ToolOutcomeStatus.SUCCEEDED)
        put("retained", false)
    }.toString())
}

private fun failure(message: String) = outcome(false) { put("error", message) }
private fun outcome(ok: Boolean, fields: JsonObjectBuilder.() -> Unit) = ToolExecutionResult(
    if (ok) ToolOutcomeStatus.SUCCEEDED else ToolOutcomeStatus.FAILED,
    buildJsonObject { put("ok", ok); fields() }.toString(),
    privateToTurn = true,
)
