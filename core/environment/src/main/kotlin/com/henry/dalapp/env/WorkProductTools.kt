package com.henry.dalapp.env

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.office.OfficeDocumentException
import com.henry.dalapp.env.office.OfficeDocuments
import com.henry.dalapp.model.WorkspacePath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import java.io.IOException

/** The sketch is a private tool attachment, not a delivered work product. */
data class SlideSketch(val image: MessageAttachment, val warnings: List<String> = emptyList())

fun interface SlidePreview {
    fun sketch(page: JsonObject): SlideSketch
}

fun ImageSnapshot.saveSlide(page: JsonObject, png: ByteArray, warnings: List<String>): SlideSketch {
    val number = page.getValue("page").jsonPrimitive.int
    return SlideSketch(save("slide-$number-layout.png", ImageFileFormat.PNG.mime, png), warnings)
}

/** The host owns staged bytes until the tool receipt is committed. */
fun interface GroupFileSnapshot {
    fun save(name: String, mime: String, bytes: ByteArray): MessageAttachment
}

/** These tools operate on the assistant's own files, never the selected SSH endpoint or memory. */
internal class WorkProductTools(
    home: WorkspacePort,
    private val commands: CommandSession?,
    private val attachments: TurnAttachmentTool?,
    private val preview: SlidePreview?,
    private val run: RunFiles = RunFiles(home.files),
    private val groupFile: GroupFileSnapshot? = null,
) {
    private val files = home.files
    private val target = ToolWorkspace(home.status.id, home.status.name)
    private val outputField = requireNotNull(home.status.kind.outputField)

    init { require(run.space === files && target.id == LOCAL_WORKSPACE_ID && !files.markdownOnly) }

    fun tools() = buildList<AgentTool> {
        if (attachments != null) add(ProductTool(importAttachmentDefinition))
        add(ProductTool(inspectDefinition(preview != null)))
        add(ProductTool(editDefinition))
        add(ProductTool(presentDefinition(groupFile != null)))
    }

    private inner class ProductTool(override val definition: ToolDefinition) : AgentTool {
        override val deliversResult get() = definition.name == ToolNames.PRESENT
        override fun workspaceFor(arguments: JsonObject) = target
        override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

        override suspend fun prepare(arguments: JsonObject): PreparedTool {
            commands?.conflict(target.id)?.let { return it }
            return try {
                val fields = definition.parametersSchema.getValue("properties").jsonObject
                require(arguments.keys.all { it in fields }) { "Unexpected field. This tool uses your home workspace." }
                val path = arguments.path("path")
                when (definition.name) {
                    IMPORT_ATTACHMENT_TOOL_NAME -> {
                        val id = requireNotNull(arguments["id"].patchString())
                        val reader = checkNotNull(attachments)
                        val file = requireNotNull(reader.source(id)) { "Attachment not found for this turn." }
                        create(path, buildJsonObject {
                            put("name", file.name); put("sizeBytes", file.sizeBytes)
                        }) { reader.workingCopy(id) }
                    }
                    ToolNames.READ_OFFICE -> {
                        val page = if ("page" !in arguments) 1 else requireNotNull(arguments["page"].number())
                        val sketch = when (arguments["preview"]) {
                            null, JsonPrimitive(false) -> false
                            JsonPrimitive(true) -> true
                            else -> throw IllegalArgumentException("Expected a boolean preview value.")
                        }
                        action { inspect(path, page, sketch) }
                    }
                    ToolNames.EDIT_OFFICE -> {
                        val output = arguments.path("output")
                        val changes = requireNotNull(arguments["changes"] as? JsonArray)
                        val extension = path.substringAfterLast('.', "").lowercase()
                        require(extension in OfficeDocuments.formats && output.endsWith(".$extension", true)) {
                            "Use the same .pptx, .docx or .xlsx extension for source and output."
                        }
                        val before = files.readShared { version(path, requireFile(path, MessageAttachment.MAX_BYTES)) }
                        create(output, buildJsonObject { put("source", path); put("changes", changes) }) {
                            val source = view.read(path, before.entry?.size)
                            if (source.fingerprint() != before.digest) throw WorkspaceConflict(listOf(path))
                            OfficeDocuments.edit(source, changes, expectedFormat = extension)
                        }
                    }
                    ToolNames.PRESENT -> {
                        // Public delivery authorizes a version, not whatever later occupies this path.
                        val approved = if (groupFile == null) null else files.readShared {
                            version(path, requireFile(path, MessageAttachment.MAX_BYTES))
                        }
                        val preview = approved?.let { buildJsonObject {
                            target.receiptFields().forEach { (key, value) -> put(key, value) }
                            put("path", path); put("sizeBytes", checkNotNull(it.entry).size)
                        } }
                        action(preview) { present(path, approved) }
                    }
                    else -> error("Unknown work product operation")
                }
            } catch (e: Exception) { PreparedTool(failed(e)) }
        }
    }

    private suspend fun inspect(path: String, page: Int, sketch: Boolean) = files.exclusive {
        val entry = requireFile(path, MessageAttachment.MAX_BYTES)
        val source = files.view.read(path, entry.size)
        val info = OfficeDocuments.inspect(source, page)
        currentCoroutineContext().ensureActive()
        require(!sketch || info["format"].patchString() == "pptx") { "Layout sketches are available for PPTX slides." }
        if (files.view.stat(path) != entry) throw WorkspaceConflict(listOf(path))
        val rendered = if (sketch) checkNotNull(preview).sketch(info) else null
        currentCoroutineContext().ensureActive()
        run.observeBinary(path, entry, source)
        val warnings = (info["warnings"] as? JsonArray)?.let { existing ->
            if (rendered == null || rendered.warnings.isEmpty()) existing
            else JsonArray((existing.mapNotNull { (it as? JsonPrimitive)?.content } + rendered.warnings).distinct().map(::JsonPrimitive))
        }
        result(listOfNotNull(rendered?.image)) {
            put("path", path)
            for ((key, value) in info) put(key, if (key == "warnings" && warnings != null) warnings else value)
        }
    }

    /** No bytes are imported, parsed or staged while an approval is pending. Recheck both ends after approval. */
    private suspend fun create(path: String, detail: JsonObject, produce: suspend FileSpace.() -> ByteArray): PreparedTool {
        fun exists(): Nothing = throw FilePathFailure("destination_exists", path, "Destination exists. Choose a new path.")
        val batch = files.exclusive {
            if (files.view.stat(path) != null) exists()
            FileBatch(run).apply {
                capture(path)
                if (entry(path) != null) exists()
            }
        }
        val fields = buildJsonObject {
            put("path", path); put("mode", "create")
            detail.forEach { (key, value) -> put(key, value) }
        }
        return action(JsonObject(fields + target.receiptFields())) {
            files.exclusive {
                currentCoroutineContext().ensureActive()
                val bytes = files.produce()
                currentCoroutineContext().ensureActive()
                batch.save(path, bytes)
                val warning = batch.commit()
                result {
                    put("path", path); put("sizeBytes", bytes.size)
                    if (warning != null) put("warning", warning)
                }
            }
        }
    }

    private fun action(preview: JsonObject? = null, perform: suspend () -> ToolExecutionResult) = PreparedTool(preview) {
        try { commands?.conflict(target.id)?.failure ?: perform() } catch (e: Exception) { failed(e) }
    }

    private suspend fun requireFile(path: String, max: Long): FileEntry {
        val entry = files.view.stat(path) ?: throw FilePathFailure("file_not_found", path, "File unavailable: $path")
        if (entry.directory || entry.blocked) throw SecurityException()
        if (entry.size == 0L) throw FilePathFailure("empty_file", path, "Empty file: $path")
        if (entry.size !in 1L..max) throw FilePathFailure("file_size_limit", path, "File exceeds $max bytes")
        (files.backend as? LocalFiles)?.checkProductSource(path)
        return entry
    }

    private suspend fun present(path: String, approved: FileVersion?) = files.readShared {
        val before = requireFile(path, if (groupFile == null) WorkspacePath.MAX_DELIVERY_BYTES else MessageAttachment.MAX_BYTES)
        val format = path.substringAfterLast('.', "").lowercase().takeIf { it in OfficeDocuments.formats }
        val backend = files.backend
        val bytes = when {
            groupFile == null && format == null -> null
            backend is LocalFiles -> backend.readDelivery(path, before.size)
            else -> files.view.read(path, before.size)
        }
        val checked = version(path, before, bytes, format)
        if (approved != null && !approved.matches(checked)) throw WorkspaceConflict(listOf(path))
        val attachment = groupFile?.let { sink ->
            val name = path.substringAfterLast('/')
            sink.save(name, GROUP_FILE_MIME, checkNotNull(bytes)).also {
                check(it.isGroupFileSnapshot() && it.name == name && it.sizeBytes == before.size)
            }
        }
        result(listOfNotNull(attachment)) {
            put("path", path); put("sizeBytes", before.size); put("digest", checkNotNull(checked.digest))
            if (attachment == null) putJsonArray(outputField) { add(path) }
        }
    }

    private suspend fun version(path: String, before: FileEntry, bytes: ByteArray? = null, officeFormat: String? = null): FileVersion {
        val snapshot = FileVersion(before, bytes?.fingerprint() ?: files.backend.digest(path))
        if (run.contentChanged(path, snapshot)) throw WorkspaceConflict(listOf(path))
        if (officeFormat != null) OfficeDocuments.verifyDelivery(checkNotNull(bytes), officeFormat)
        currentCoroutineContext().ensureActive()
        if (files.view.stat(path) != before) throw WorkspaceConflict(listOf(path))
        return snapshot
    }

    private fun result(attachments: List<MessageAttachment> = emptyList(), fields: JsonObjectBuilder.() -> Unit) =
        ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
            target.receiptFields().forEach { (key, value) -> put(key, value) }
            put("scope", WORKSPACE_SCOPE); put("ok", true)
            fields()
        }.toString(), attachments = attachments)

    private suspend fun failed(e: Exception): ToolExecutionResult {
        if (e is CancellationException) throw e
        currentCoroutineContext().ensureActive()
        return ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
            target.receiptFields().forEach { (key, value) -> put(key, value) }
            put("ok", false)
            when (e) {
                is FilePathFailure -> { put("error", e.code); put("path", e.path); put("message", e.message) }
                is OfficeDocumentException -> put("error", e.code)
                is WorkspaceConflict -> { put("error", "workspace_conflict"); put("conflictPaths", JsonArray(e.paths.map(::JsonPrimitive))) }
                is IncompleteCommit -> { put("error", "rollback_unconfirmed"); put("recoveryPath", e.recoveryPath) }
                is SecurityException -> put("error", "invalid_path")
                is IllegalArgumentException -> { put("error", "invalid_input"); put("message", e.message) }
                is IOException -> put("error", "file_unavailable")
                else -> put("error", "workspace_operation_failed")
            }
        }.toString())
    }
}

private fun JsonObject.path(key: String): String {
    val path = requireNotNull(get(key).patchString()) { "Missing $key" }
    require(WorkspacePath.deliverySegments(path) != null) { "Expected a relative file path: $key" }
    return path
}

private fun JsonElement?.number() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
