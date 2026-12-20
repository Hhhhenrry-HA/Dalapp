package com.henry.dalapp.env

import com.henry.dalapp.agent.MemoryDescription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

internal data class FileMutation(val batch: FileBatch, val receipt: JsonObject, val outputs: List<String> = emptyList())

internal class FilePathFailure(val code: String, val path: String, message: String) : IllegalArgumentException(message)

// FileSystemException.message embeds absolute paths, including the private staging directory.
internal fun Exception.fileErrorDetail(): String =
    if (this is java.nio.file.FileSystemException) javaClass.simpleName else message.orEmpty()

private fun List<FileEntry>.source(path: String) = firstOrNull()
    ?: throw FilePathFailure("path_not_found", path, "Path not found: $path")

private fun JsonObject.string(key: String): String = this[key].patchString() ?: error("Expected a string: $key")
internal fun String.textBytes(): ByteArray {
    require('\u0000' !in this) { "Expected text without NUL bytes" }
    return encodeToByteArray(throwOnInvalidSequence = true)
}

internal fun imageType(path: String): String? = when (path.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    else -> null
}

internal fun FileSpace.textPath(raw: String): String = view.path(raw).also {
    require(!raw.endsWith('/') && imageType(it) == null) { "Expected a text file path: $raw" }
    checkFile(it)
}

internal suspend fun RunFiles.plan(name: String, args: JsonObject): FileMutation {
    val batch = FileBatch(this)
    return when (name) {
        ToolNames.APPLY_PATCH -> PatchPlan(this, batch).plan(parseFilePatches(args))
        ToolNames.WRITE -> {
            val path = space.textPath(args.string("path"))
            val requested = args.string("content")
            val before = batch.capture(path, text = true)?.fileText()
            val retained = if (space.markdownOnly && before != null && MemoryDescription.parse(requested) == null) {
                MemoryDescription.parse(before)
            } else null
            val text = if (retained == null) requested else MemoryDescription.compose(retained, requested, checkNotNull(before))
            val bytes = text.textBytes()
            batch.save(path, bytes, if (before == null) null else path)
            FileMutation(batch, buildJsonObject {
                put("path", path)
                if (retained != null) put("descriptionPreserved", true)
                put("mode", if (before == null) "create" else "overwrite")
                put("created", before == null)
                put("overwritten", before != null)
                put("sizeBytes", bytes.size)
                put("totalLines", if (text.isEmpty()) 0 else text.lineSequence().count())
            }, listOf(path))
        }
        ToolNames.DELETE -> {
            val path = space.view.path(args.string("path"))
            val entries = batch.tree(path)
            val item = entries.source(path)
            batch.remove(path, entries)
            FileMutation(batch, buildJsonObject {
                put("path", path)
                put("mode", if (item.directory) "directory" else "file")
                put("removedCount", entries.count { !it.directory })
            })
        }
        ToolNames.MOVE -> {
            val from = space.view.path(args.string("fromPath"))
            val to = space.view.path(args.string("toPath"))
            val overwrite = args["overwrite"] ?: JsonPrimitive(false)
            require(overwrite == JsonPrimitive(true) || overwrite == JsonPrimitive(false)) { "overwrite must be a boolean" }
            require(!to.startsWith("$from/") && !from.startsWith("$to/")) { "Overlapping source and destination" }
            val entries = batch.tree(from)
            val item = entries.source(from)
            if (!item.directory) {
                space.checkFile(to)
                require(imageType(from) == imageType(to)) { "Moving a file does not convert its image format." }
            }
            val previous = if (from == to) emptyList() else batch.tree(to)
            if (previous.isNotEmpty()) {
                if (overwrite != JsonPrimitive(true)) throw FilePathFailure("destination_exists", to, "Destination exists: $to")
                require(item.directory == previous.first().directory) { "Destination has another type: $to" }
                batch.remove(to, previous)
            }
            if (from != to) batch.move(from, to, entries)
            FileMutation(batch, buildJsonObject {
                put("fromPath", from)
                put("toPath", to)
                put("overwritten", previous.isNotEmpty())
                put("replacedCount", previous.count { !it.directory })
                put("mode", if (item.directory) "directory" else "file")
                put("movedCount", if (from == to) 0 else entries.count { !it.directory })
                put("noOp", from == to)
            }, if (item.directory || from == to) emptyList() else listOf(to))
        }
        else -> error("Unknown file operation: $name")
    }
}

/** Each file's edits refer to its pre-edit text, while file operations see earlier operations in this batch. */
private class PatchPlan(private val run: RunFiles, private val batch: FileBatch) {
    private data class Document(val text: String, val original: String?)
    private val virtual = linkedMapOf<String, Document?>()
    private val edited = mutableSetOf<String>()
    private val changes = mutableListOf<JsonObject>()
    private val changed = linkedSetOf<String>()
    private var editsApplied = 0

    suspend fun plan(files: List<FilePatch>): FileMutation {
        val touches = files.flatMap { listOfNotNull(it.path, it.moveTo) }.groupingBy { it }.eachCount()
        for ((index, file) in files.withIndex()) {
            currentCoroutineContext().ensureActive()
            try {
                apply(file, touches[file.path] == 1 && file.moveTo == null && file.edits.isNotEmpty())
            } catch (e: CancellationException) {
                throw e
            } catch (e: WorkspaceConflict) {
                val issue = e.detail ?: patchIssue("workspace_conflict", e.message.orEmpty(), file.path)
                throw WorkspaceConflict(e.paths, JsonObject(issue + ("fileIndex" to JsonPrimitive(index))))
            } catch (e: Exception) {
                val issue = (e as? PatchFailure)?.issue ?: patchIssue("file_operation_failed", e.fileErrorDetail(), file.path)
                throw PatchFailure(JsonObject(issue + ("fileIndex" to JsonPrimitive(index))))
            }
        }
        fun count(action: String) = changes.count { it["action"] == JsonPrimitive(action) }
        return FileMutation(batch, buildJsonObject {
            put("phase", if (changes.isEmpty()) "unchanged" else "applied")
            put("filesChanged", changed.size)
            put("addedCount", count("add"))
            put("updatedCount", count("update"))
            put("deletedCount", count("delete"))
            put("movedCount", count("move"))
            put("editsApplied", editsApplied)
            put("changes", JsonArray(changes))
            if (batch.rebasedPaths.isNotEmpty()) put("rebasedPaths", JsonArray(batch.rebasedPaths.map(::JsonPrimitive)))
        }, changed.filter { virtual[it] != null })
    }

    private suspend fun load(path: String, rebase: Boolean = false): Document? {
        if (path !in virtual) {
            val text = batch.capture(path, text = true, allowRebase = rebase)?.fileText()
            virtual[path] = text?.let { Document(it, path) }
        }
        return virtual[path]
    }

    private fun change(action: String, path: String, fields: JsonObjectBuilder.() -> Unit = {}) {
        changed += path
        changes += buildJsonObject { put("action", action); put("path", path); fields() }
    }

    private suspend fun apply(file: FilePatch, rebase: Boolean) {
        val path = run.space.textPath(file.path)
        val existing = load(path, rebase)
        if (path in batch.rebasedPaths) {
            val before = run.priorText(path)
            if (existing == null || before == null ||
                !canRebase(before, existing.text, file.edits, run.observedRows(path, existing.text))) {
                throw WorkspaceConflict(listOf(path), existing?.let { patchConflictContext(it.text, file.edits, path, before) })
            }
        }
        if (file.content != null) {
            if (existing != null) throw PatchFailure(patchIssue("destination_exists", "File already exists.", path))
            batch.save(path, file.content.textBytes())
            virtual[path] = Document(file.content, null)
            change("add", path)
            return
        }
        if (existing == null) throw PatchFailure(patchIssue("file_not_found", "File not found.", path))
        if (file.delete) {
            batch.remove(path)
            virtual[path] = null
            change("delete", path)
            return
        }
        val target = file.moveTo?.let { run.space.textPath(it) } ?: path
        val applied = if (file.edits.isEmpty()) null else {
            if (path in edited || target in edited) throw PatchFailure(patchIssue("duplicate_file_edits", "Group edits in one file entry.", path))
            edited += path
            edited += target
            patchText(existing.text, file.edits, path)
        }
        if (path != target) {
            if (load(target) != null) throw PatchFailure(patchIssue("destination_exists", "File already exists.", target))
            batch.move(path, target)
            virtual[path] = null
            virtual[target] = existing
            changed += path
            change("move", target) { put("fromPath", path); put("toPath", target) }
        }
        if (applied != null && existing.text != applied.content) {
            batch.save(target, applied.content.textBytes(), existing.original)
            virtual[target] = existing.copy(text = applied.content)
            editsApplied += applied.results.size
            change("update", target) { put("edits", applied.results) }
        }
    }
}
