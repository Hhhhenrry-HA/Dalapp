package com.henry.dalapp.env

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class FilePatch(
    val path: String,
    val content: String?,
    val delete: Boolean,
    val moveTo: String?,
    val edits: List<JsonObject>,
)

internal class PatchFailure(val issue: JsonObject) :
    IllegalArgumentException((issue["message"] as? JsonPrimitive)?.contentOrNull)

private val rootFields = setOf("scope", "files")
private val fileFields = setOf("path", "content", "delete", "moveTo", "edits")
private val editFields = setOf("oldString", "startLine", "endLine", "insertAtLine", "newString")
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

internal fun patchIssue(
    code: String,
    message: String,
    path: String? = null,
    fileIndex: Int? = null,
    editIndex: Int? = null,
    detail: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
): JsonObject = buildJsonObject {
    put("code", code)
    put("message", message)
    if (path != null) put("path", path)
    if (fileIndex != null) put("fileIndex", fileIndex)
    if (editIndex != null) put("editIndex", editIndex)
    detail()
}

internal fun parseFilePatches(args: JsonObject): List<FilePatch> {
    val files = args["files"] as? JsonArray
    if (args.keys.any { it !in rootFields } || files.isNullOrEmpty()) invalidPatch("Provide a non-empty files array.")
    if ("scope" in args && args["scope"].patchString().isNullOrBlank()) invalidPatch("scope must be a non-empty string.")
    return files.mapIndexed { fileIndex, item ->
        val file = item as? JsonObject ?: invalidPatch("Each file needs a path.", fileIndex = fileIndex)
        val path = file["path"].patchString()?.takeIf { it.isNotBlank() }
            ?: invalidPatch("Each file needs a path.", fileIndex = fileIndex)
        fun invalid(message: String): Nothing = invalidPatch(message, path, fileIndex)
        if (file.keys.any { it !in fileFields }) invalid("File entries use path with content, delete, moveTo, or edits.")
        val add = "content" in file
        val delete = "delete" in file
        val move = "moveTo" in file
        val update = "edits" in file
        val content = file["content"].patchString()
        if (add && !delete && !move && !update && content != null) {
            FilePatch(path, content, false, null, emptyList())
        } else if (delete && !add && !move && !update && file["delete"] == JsonPrimitive(true)) {
            FilePatch(path, null, true, null, emptyList())
        } else {
            if (add || delete || (!move && !update)) {
                invalid("Use content to add, delete: true to remove, or moveTo and/or edits for an existing file.")
            }
            val destination = if (move) {
                file["moveTo"].patchString()?.takeIf { it.isNotBlank() } ?: invalid("moveTo must be a destination path.")
            } else null
            val edits = if (update) {
                (file["edits"] as? JsonArray)?.takeIf { it.isNotEmpty() } ?: invalid("edits must be a non-empty array.")
            } else emptyList()
            val validated = if (update) checkedPatchEdits(edits, path, fileIndex) else emptyList()
            FilePatch(path, null, false, destination, validated)
        }
    }
}

internal fun checkedPatchEdits(edits: List<JsonElement>, path: String, fileIndex: Int? = null): List<JsonObject> {
    if (edits.isEmpty()) invalidPatch("edits must be a non-empty array.", path, fileIndex)
    val validated = edits.mapIndexed { index, item ->
        fun invalid(message: String): Nothing = invalidPatch(message, path, fileIndex, index)
        val edit = item as? JsonObject ?: invalid("Each edit needs a string newString and one valid location.")
        if (edit.keys.any { it !in editFields } || edit["newString"].patchString() == null) {
            invalid("Each edit needs a string newString and one valid location.")
        }
        val old = "oldString" in edit
        val range = "startLine" in edit || "endLine" in edit
        val insert = "insertAtLine" in edit
        if (listOf(old, range, insert).count { it } != 1) {
            invalid("Choose oldString, startLine/endLine, or insertAtLine for this edit.")
        }
        if (old && edit["oldString"].patchString().isNullOrEmpty()) invalid("oldString must be non-empty text.")
        if (range && (edit["startLine"].patchLineNumber() == null || edit["endLine"].patchLineNumber() == null)) {
            invalid("startLine and endLine must be positive integers.")
        }
        if (insert && edit["insertAtLine"].patchLineNumber() == null) invalid("insertAtLine must be a positive integer.")
        edit
    }
    if (validated.any { ("oldString" in it) != ("oldString" in validated.first()) }) {
        invalidPatch("Use either oldString or line numbers for all edits to this file.", path, fileIndex)
    }
    return validated
}

internal fun JsonElement?.patchString(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonElement?.patchLineNumber(): Long? {
    val number = (this as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull ?: return null
    return try {
        number.toBigDecimalOrNull()?.longValueExact()?.takeIf { it in 1..MAX_SAFE_INTEGER }
    } catch (_: ArithmeticException) {
        null
    }
}

private fun invalidPatch(message: String, path: String? = null, fileIndex: Int? = null, editIndex: Int? = null): Nothing =
    throw PatchFailure(patchIssue("apply_patch_invalid_input", message, path, fileIndex, editIndex))
