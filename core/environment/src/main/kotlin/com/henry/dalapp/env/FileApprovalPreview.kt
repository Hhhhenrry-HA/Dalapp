package com.henry.dalapp.env

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A prepared preview describes the actual target. Raw arguments alone can only warn of a possible overwrite. */
enum class FileEffect { CREATE, UPDATE, DELETE, MOVE, WRITE }
data class FileChange(val effect: FileEffect, val path: String, val destination: String? = null)
data class FileApprovalPreview(val changes: List<FileChange>, val mayOverwrite: Boolean)

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.flag(key: String) = get(key) == JsonPrimitive(true)
private fun JsonObject.objects(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

fun JsonObject.patchChanges(): List<FileChange> = objects("changes").mapNotNull { change ->
    val path = change.text("path") ?: return@mapNotNull null
    when (change.text("action")) {
        "add" -> FileChange(FileEffect.CREATE, path)
        "update" -> FileChange(FileEffect.UPDATE, path)
        "delete" -> FileChange(FileEffect.DELETE, path)
        "move" -> FileChange(FileEffect.MOVE, change.text("fromPath") ?: return@mapNotNull null, change.text("toPath"))
        else -> null
    }
}

fun fileApprovalPreview(name: String, args: JsonObject, preview: JsonObject? = null): FileApprovalPreview? {
    fun field(key: String) = preview?.text(key) ?: args.text(key)
    fun change(effect: FileEffect) = listOfNotNull(field("path")?.let { FileChange(effect, it) })
    val changes = when (name) {
        ToolNames.WRITE -> change(if (preview?.flag("created") == true) FileEffect.CREATE else FileEffect.WRITE)
        ToolNames.DELETE -> change(FileEffect.DELETE)
        ToolNames.MOVE -> listOfNotNull(field("fromPath")?.let { FileChange(FileEffect.MOVE, it, field("toPath")) })
        ToolNames.APPLY_PATCH -> preview?.takeIf { "changes" in it }?.patchChanges() ?: args.objects("files").flatMap { file ->
            val path = file.text("path") ?: return@flatMap emptyList()
            val destination = file.text("moveTo")
            buildList {
                if (file.flag("delete")) add(FileChange(FileEffect.DELETE, path))
                if (file.text("content") != null) add(FileChange(FileEffect.CREATE, path))
                if (destination != null) add(FileChange(FileEffect.MOVE, path, destination))
                if (file.objects("edits").isNotEmpty()) add(FileChange(FileEffect.UPDATE, destination ?: path))
            }
        }
        else -> return null
    }
    val overwrite = preview?.get("overwritten")?.let { it == JsonPrimitive(true) }
        ?: (name == ToolNames.WRITE || (name == ToolNames.MOVE && args.flag("overwrite")))
    return FileApprovalPreview(changes, overwrite)
}
