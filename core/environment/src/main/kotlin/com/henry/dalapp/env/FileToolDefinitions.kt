package com.henry.dalapp.env

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ToolDefinition
import kotlinx.serialization.json.*

const val WORKSPACE_SCOPE = "workspace"
const val MEMORY_SCOPE = "memory"
const val SHARED_SCOPE = "shared"

internal fun field(type: String, description: String, extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("type", type)
    put("description", description)
    extra()
}

internal fun schema(vararg required: String, fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject(fields))
    put("required", JsonArray(required.map(::JsonPrimitive)))
    put("additionalProperties", false)
}

private val patchFiles = field("array", "File operations in order. Group edits to the same file in one entry.") {
    put("minItems", 1)
    put("items", schema("path") {
        put("path", field("string", "Root-relative text file path."))
        put("content", field("string", "Full text to create a new file at an unused path."))
        put("delete", field("boolean", "Set true to remove this file."))
        put("moveTo", field("string", "Unused path to move this file to. May accompany edits."))
        put("edits", field("array", "Use line positions or oldString for the entire file. Locations refer to its pre-edit text.") {
            put("minItems", 1)
            put("items", schema("newString") {
                fun position(hint: String) = field("integer", hint) { put("minimum", 1) }
                put("startLine", position("First numbered line to replace, inclusive."))
                put("endLine", position("Last numbered line to replace, inclusive."))
                put("insertAtLine", position("Insert before this line. Use totalLines + 1 to append."))
                put("oldString", field("string", "Unique fragment or consecutive complete numbered lines copied from read.") { put("minLength", 1) })
                put("newString", field("string", "Replacement or inserted text without line numbers. An empty replacement removes the selection."))
            })
        })
    })
}

internal fun fileDefinitions(memory: Boolean, images: ImageSnapshot?, shared: Boolean = false): List<ToolDefinition> = buildList {
    val scope = field("string", buildString {
        append("workspace (default) uses paths relative to the selected directory.")
        if (memory) append(" memory uses .md paths in your private memory.")
        if (shared) append(" shared uses .md paths in the user's shared memory, which other permitted assistants also read and edit.")
    }) {
        put("enum", buildJsonArray { add(WORKSPACE_SCOPE); if (memory) add(MEMORY_SCOPE); if (shared) add(SHARED_SCOPE) })
    }
    addAll(lookupDefinitions(scope))
    fun mutation(name: String, description: String, vararg required: String, fields: JsonObjectBuilder.() -> Unit) {
        add(ToolDefinition(name, description, schema(*required) { put("scope", scope); fields() }, readOnly = false))
    }
    mutation(ToolNames.WRITE,
        "Create or overwrite a UTF-8 text file, including missing parent directories. Returns path, mode (create or overwrite), sizeBytes and totalLines. Use apply_patch for partial edits." +
            if (memory || shared) " In memory scopes, omitting an existing directory description keeps its first line and returns descriptionPreserved=true. Use apply_patch to remove it." else "",
        "path", "content") {
        put("path", field("string", "Target file."))
        put("content", field("string", "Complete new file text."))
    }
    mutation(ToolNames.APPLY_PATCH, """
        Edit, create, move or delete related text files in one scope. The batch is checked before saving.
        Use read for current line numbers. Choose content to create, delete to remove, or edits and/or moveTo to update.
        Returns ok, phase (applied, unchanged or failed), changes, filesChanged and editsApplied. An unchanged batch succeeded without modifying files.
        On failure, issue identifies the file and edit. Compare expected with numbered candidates when available. Read conflictPaths before retrying. If recoveryPath is present, verify the affected files before making further changes.
    """.trimIndent(), "files") { put("files", patchFiles) }
    mutation(ToolNames.MOVE,
        "Move or rename a file or a whole directory. Returns fromPath, toPath, mode, overwritten and movedCount. The same path succeeds with noOp true; an empty directory moves with zero files.",
        "fromPath", "toPath") {
        put("fromPath", field("string", "Existing file or directory."))
        put("toPath", field("string", "New path in the same scope, including the destination name."))
        put("overwrite", field("boolean", "Replace the entire destination of the same type if it exists. Default false."))
    }
    mutation(ToolNames.DELETE,
        "Remove one file or a directory and all its contents. Returns path, mode and removedCount. Removing an empty directory reports zero files.",
        "path") { put("path", field("string", "File or directory below the root.")) }
    if (images != null) add(ToolDefinition(ToolNames.READ_IMAGE,
        "Inspect a ${images.formatList} file in the selected workspace. The receipt gives ok, scope, path, mimeType and sizeBytes for the source; " +
            "imageMimeType and imageBytes describe the preview. Large images may be resized and animations use the first frame. " +
            "A preview is for inspection, not a file delivery or a new drawing. A failed read returns ok=false, error and message.",
        schema("path") { put("path", field("string", "Workspace-relative image path. Maximum ${MessageAttachment.MAX_BYTES} bytes.")) }))
}
