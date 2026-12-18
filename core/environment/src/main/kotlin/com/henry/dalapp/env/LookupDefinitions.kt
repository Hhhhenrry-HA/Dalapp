package com.henry.dalapp.env

import com.henry.dalapp.agent.ToolDefinition
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val LOOKUP_LS_DEFAULT = 100
internal const val LOOKUP_LS_MAX = 300
internal const val LOOKUP_RESULT_LIMIT = 100
internal const val LOOKUP_READ_LIMIT = 2000
internal const val LOOKUP_CONTEXT_LIMIT = 5
internal const val LOOKUP_CHAR_BUDGET = 50 * 1024

internal fun lookupDefinitions(scope: JsonObject): List<ToolDefinition> {
    fun field(type: String, description: String, min: Int? = null, max: Int? = null, values: List<String> = emptyList()) =
        buildJsonObject {
            put("type", type)
            put("description", description)
            min?.let { put("minimum", it) }
            max?.let { put("maximum", it) }
            if (values.isNotEmpty()) put("enum", buildJsonArray { values.forEach { add(it) } })
        }
    fun definition(name: String, description: String, required: String, vararg fields: Pair<String, JsonObject>) =
        ToolDefinition(
            name = name,
            description = description,
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("scope", scope)
                    fields.forEach { (key, value) -> put(key, value) }
                })
                put("required", buildJsonArray { add(required) })
                put("additionalProperties", false)
            },
            readOnly = true,
        )
    fun pageLimit(default: Int, max: Int, units: String) =
        field("integer", "$units per page. Default $default, max $max.", 1, max)
    val directory = field("string", "Root-relative directory. An empty path names the root.")
    val searchPath = field("string", "Optional root-relative directory or exact file. Omit to search from the root.")
    val skip = field("integer", "Results to skip. Default 0.", 0)
    val resultLimit = pageLimit(LOOKUP_RESULT_LIMIT, LOOKUP_RESULT_LIMIT, "Results")
    return listOf(
        definition(
            ToolNames.LS,
            "List the immediate files and directories under a path. Returns items with root-relative paths and types; blocked items cannot be opened. Use nextOffset to continue through total entries.",
            "path",
            "path" to directory,
            "offset" to field("integer", "1-based entry offset. Default 1.", 1),
            "limit" to pageLimit(LOOKUP_LS_DEFAULT, LOOKUP_LS_MAX, "Entries"),
        ),
        definition(
            ToolNames.GLOB,
            "Find files by name or path. Returns items and total accessible matches. Use nextOffset when a page is truncated. searchComplete is false when paths could not be checked; see skippedPaths and readErrors.",
            "pattern",
            "pattern" to field("string", "Case-insensitive glob. A pattern without / matches basenames at any depth; **/ also matches zero directories."),
            "path" to searchPath,
            "offset" to skip,
            "limit" to resultLimit,
        ),
        definition(
            ToolNames.GREP,
            "Search text line by line, case-insensitively. Returns items in the chosen outputMode and nextOffset for the next page. When searchComplete is false, matchesFound counts only inspected matches; skippedPaths and readErrors explain inaccessible or non-text files.",
            "pattern",
            "pattern" to field("string", "Regular expression, or literal text when useRegex is false."),
            "path" to searchPath,
            "include" to field("string", "Optional glob to select file paths before searching their contents."),
            "outputMode" to field("string", "Matching lines with context, matching file paths, or per-file match counts. Default content.", values = listOf("content", "files_with_matches", "count")),
            "limit" to resultLimit,
            "offset" to skip,
            "contextLines" to field("integer", "Lines before and after a match in content mode. Default 0, max $LOOKUP_CONTEXT_LIMIT.", 0, LOOKUP_CONTEXT_LIMIT),
            "useRegex" to field("boolean", "Default true. Set false for a literal search."),
        ),
        definition(
            ToolNames.READ,
            "Read a UTF-8 file as numbered lines, or list a directory. Use offset and limit for a section; use tail for the end of a file. startLine and endLine locate the returned text; column and endColumn show its first and last columns. Use nextOffset and nextColumn to continue, or previousOffset and previousEndColumn to go back. A null offset means there is no more text in that direction.",
            "path",
            "path" to field("string", "Root-relative file or directory. An empty path names the root directory."),
            "offset" to field("integer", "1-based line or entry offset. Default 1.", 1),
            "limit" to pageLimit(LOOKUP_READ_LIMIT, LOOKUP_READ_LIMIT, "Lines or entries"),
            "tail" to field("integer", "Last N lines of a file, max $LOOKUP_READ_LIMIT. Used on its own, without offset, limit or columns.", 1, LOOKUP_READ_LIMIT),
            "column" to field("integer", "1-based UTF-16 start column on offset. Default 1. Use nextColumn to resume a partial line.", 1),
            "endColumn" to field("integer", "1-based inclusive UTF-16 end column on offset. Use previousEndColumn with previousOffset and limit 1 to read the preceding fragment, starting at its right edge.", 1),
        ),
    )
}
