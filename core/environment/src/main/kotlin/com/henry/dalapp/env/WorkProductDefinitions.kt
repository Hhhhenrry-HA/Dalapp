package com.henry.dalapp.env

import com.henry.dalapp.agent.IMPORT_ATTACHMENT_TOOL_NAME
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.TURN_ATTACHMENT_TOOL_NAME
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.model.WorkspacePath
import kotlinx.serialization.json.*

private const val HOME = "Paths are relative to your home workspace (local), independent of the default SSH target."
private val inputPath = field("string", "Existing file in your home workspace.")
private val newPath = field("string", "Unused destination path including the filename and extension. Missing folders are created.")

val importAttachmentDefinition = ToolDefinition(IMPORT_ATTACHMENT_TOOL_NAME, """
    Copy a file attached to this turn to your workspace for editing or processing. List its id with $TURN_ATTACHMENT_TOOL_NAME.
    The original stays intact. The copy persists across turns. Returns path and sizeBytes. $HOME
""".trimIndent(), schema("id", "path") {
    put("id", field("string", "Attachment id from this turn."))
    put("path", newPath)
}, readOnly = false)

internal fun presentDefinition(group: Boolean) = ToolDefinition(ToolNames.PRESENT, if (group) """
    Attach a finished file to your public group reply. The group gets a copy of this version when the reply is published; later workspace edits leave it intact.
    Returns path, sizeBytes and digest. Maximum ${MessageAttachment.MAX_BYTES} bytes. $HOME
""".trimIndent() else """
    Give the user a file after checking the result, including binary files produced by scripts.
    Returns path, sizeBytes and digest. The file stays in place; changing or removing it invalidates this link.
    Use a new filename for further revisions. Maximum ${WorkspacePath.MAX_DELIVERY_BYTES} bytes. $HOME
""".trimIndent(), schema("path") { put("path", inputPath) }, readOnly = !group)

internal fun inspectDefinition(preview: Boolean) = ToolDefinition(ToolNames.READ_OFFICE, """
    Inspect one page of a PPTX, DOCX or XLSX. Returns format, page, pageCount and warnings.
    Slides have dimensions in points and shapes with approximate layout. Word and Excel return items in document order (${com.henry.dalapp.env.office.OfficeDocuments.ITEMS_PER_PAGE} paragraphs or cells per page); formulas are read-only.
    Use id and text from editable entries with ${ToolNames.EDIT_OFFICE}. Maximum ${MessageAttachment.MAX_BYTES} bytes. $HOME
""".trimIndent(), schema("path") {
    put("path", inputPath)
    put("page", field("integer", "Slide or result page number. Default 1.") { put("minimum", 1) })
    if (preview) put("preview", field("boolean", "Include a PPTX layout sketch with text and object bounds. Media and charts appear as boxes. Default false."))
})

internal val editDefinition = ToolDefinition(ToolNames.EDIT_OFFICE, """
    Edit PPTX text shapes, DOCX paragraphs or XLSX values in a new file and reopen it to check the changes. Returns path and sizeBytes.
    For Word and Excel supply text only, including numeric values as strings. Spreadsheet formulas are not recalculated.
    Use ${ToolNames.READ_OFFICE} to review the output before ${ToolNames.PRESENT}. $HOME
""".trimIndent(), schema("path", "output", "changes") {
    put("path", inputPath)
    put("output", newPath)
    put("changes", field("array", "One entry per editable item. Omitted properties keep their values.") {
        put("minItems", 1)
        put("maxItems", com.henry.dalapp.env.office.OfficeDocuments.MAX_CHANGES)
        put("items", schema("page", "id", "expected") {
            put("page", field("integer", "Inspected page number, starting at 1."))
            put("id", field("string", "Item or shape id on that page."))
            put("expected", field("string", "Exact text from the inspected item."))
            put("text", field("string", "Replacement text with the same number of line breaks."))
            put("color", field("string", "Text color in #RRGGBB notation."))
            put("fontSize", field("number", "Font size in points."))
            put("x", field("number", "Left edge in points."))
            put("y", field("number", "Top edge in points."))
            put("width", field("number", "Box width in points."))
            put("height", field("number", "Box height in points."))
        })
    })
}, readOnly = false)
