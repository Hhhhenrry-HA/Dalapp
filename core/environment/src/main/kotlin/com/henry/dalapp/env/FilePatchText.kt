package com.henry.dalapp.env

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class PatchedText(val content: String, val results: JsonArray)

internal fun patchText(content: String, edits: List<JsonObject>, path: String): PatchedText {
    val checked = checkedPatchEdits(edits, path)
    val lines = patchLines(content)
    return if ("oldString" in checked.first()) patchQuotes(content, lines, checked, path)
    else patchLinePositions(lines, checked, path)
}

private const val MAX_PATCH_CANDIDATES = 4
private const val PREVIEW_CHARS = 240
private const val PREVIEW_LINES = 8
private val lineEnding = Regex("\\r\\n|\\r|\\n")
private val numberedRow = Regex(" *([0-9]+)\\t([\\s\\S]*)")
private val tokenHint = Regex("[\\p{L}\\p{N}_$-]+")
private val trimSpace = Regex("^[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+")
private val trimSpaceEnd = Regex("[\\u0009-\\u000D\\u0020\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]+$")
private val punctuation = mapOf(
    '‘' to "'", '’' to "'", '‚' to "'", '‛' to "'", '“' to "\"", '”' to "\"", '„' to "\"", '‟' to "\"",
    '‐' to "-", '‑' to "-", '‒' to "-", '–' to "-", '—' to "-", '―' to "-", '…' to "...", '\u00A0' to " ",
)

private data class PatchLine(val text: String, val start: Int, val ending: String) {
    val end: Int get() = start + text.length
}

// Zero bytes is zero lines. Nonempty input retains the empty row after a terminal line ending.
private fun patchLines(text: String): List<PatchLine> = if (text.isEmpty()) emptyList() else buildList {
    var start = 0
    for (ending in lineEnding.findAll(text)) {
        add(PatchLine(text.substring(start, ending.range.first), start, ending.value))
        start = ending.range.last + 1
    }
    add(PatchLine(text.substring(start), start, ""))
}

/** The Read wire format is space-padded line number, tab, then the unchanged line body. */
internal fun numberedPatchQuote(text: String): Pair<Int, List<String>>? {
    var first = 0
    val rows = lineEnding.split(text).mapIndexed { i, row ->
        val match = numberedRow.matchEntire(row) ?: return null
        val number = match.groupValues[1].trimStart('0').toIntOrNull()?.takeIf { it > 0 } ?: return null
        if (i == 0) first = number
        if (number.toLong() != first.toLong() + i) return null
        match.groupValues[2]
    }
    return first to rows
}

private fun clip(text: String): String = if (text.length > PREVIEW_CHARS) text.take(PREVIEW_CHARS) + "…" else text

private fun patchCandidate(lines: List<PatchLine>, first: Long, last: Long = first, column: Int? = null): JsonObject {
    val start = first.coerceIn(1, lines.size.toLong()).toInt()
    val end = last.coerceIn(start.toLong(), lines.size.toLong()).toInt()
    val from = (start - 2).coerceAtLeast(1)
    val to = (end + 2).coerceAtMost(lines.size)
    val rendered = mutableListOf<String>()
    var truncated = false
    val width = lines.size.toString().length
    var n = from
    while (n <= to) {
        if (n == from + 4 && n < to - 2) {
            rendered.add("…")
            truncated = true
            n = to - 2
            continue
        }
        val line = lines[n - 1].text
        val offset = if (n == start && column != null) (column - 61).coerceIn(0, (line.length - PREVIEW_CHARS).coerceAtLeast(0)) else 0
        if (line.length > PREVIEW_CHARS) truncated = true
        val excerpt = (if (offset > 0) "…" else "") + clip(line.substring(offset))
        rendered.add("${n.toString().padStart(width)}\t$excerpt")
        n++
    }
    return buildJsonObject {
        put("startLine", start)
        put("endLine", end)
        if (column != null) put("startColumn", column)
        put("content", rendered.joinToString("\n"))
        if (truncated) put("truncated", true)
    }
}

/** Builds a recovery excerpt after the caller detects that an observed file changed. */
internal fun patchConflictContext(content: String, edits: List<JsonObject>, path: String, previousContent: String?): JsonObject? {
    val lines = patchLines(content)
    if (lines.isEmpty()) return null
    val previous = previousContent?.replace(lineEnding, "\n")
    for ((i, edit) in edits.withIndex()) {
        val old = edit["oldString"].patchString()
        val numbered = old?.let(::numberedPatchQuote)
        val first = numbered?.first?.toLong() ?: edit["startLine"].patchLineNumber() ?: edit["insertAtLine"].patchLineNumber()
            ?: if (old != null && previous != null) {
                val literal = old.replace(lineEnding, "\n")
                val at = previous.indexOf(literal)
                if (at < 0 || at != previous.lastIndexOf(literal)) continue
                (previous.take(at).count { it == '\n' } + 1).toLong()
            } else continue
        val last = edit["endLine"].patchLineNumber() ?: first + (numbered?.second?.size ?: 1) - 1
        return patchIssue("workspace_conflict", "The file changed after it was read. Compare the current lines before retrying.", path, editIndex = i) {
            if (old != null) put("expected", clip(old))
            put("candidates", JsonArray(listOf(patchCandidate(lines, first, last))))
        }
    }
    return null
}

private fun nearbyCandidates(lines: List<PatchLine>, old: String): List<JsonObject> {
    val hints = tokenHint.findAll(old).map { it.value }.filter { it.length > 1 }.toSet()
    if (hints.isEmpty()) return emptyList()
    return lines.mapIndexedNotNull { i, line ->
        val words = tokenHint.findAll(line.text).map { it.value }.toSet()
        val hits = words.count { it in hints }
        if (hits == 0) null else (i + 1) to hits.toDouble() / (hints.size + words.size - hits)
    }.sortedWith(compareByDescending<Pair<Int, Double>> { it.second }.thenBy { it.first })
        .take(2).map { patchCandidate(lines, it.first.toLong()) }
}

private data class MatchSpan(val start: Int, val end: Int)

private class QuoteView(val lines: List<PatchLine>) {
    private val normalizedStarts = IntArray(lines.size)
    private val normalized = buildString {
        lines.forEachIndexed { i, line ->
            if (i > 0) append('\n')
            normalizedStarts[i] = length
            append(line.text)
        }
    }

    fun exactMatches(needle: String): List<MatchSpan> = buildList {
        var match = normalized.indexOf(needle)
        while (match >= 0 && size <= MAX_PATCH_CANDIDATES) {
            add(MatchSpan(originalOffset(match), originalOffset(match + needle.length)))
            match = normalized.indexOf(needle, match + 1)
        }
    }

    private fun originalOffset(normalizedOffset: Int): Int {
        val i = normalizedStarts.binarySearch(normalizedOffset).let { if (it >= 0) it else -it - 2 }
        return lines[i].start + normalizedOffset - normalizedStarts[i]
    }

    fun candidate(span: MatchSpan): JsonObject {
        fun lineAt(offset: Int): Int = lines.binarySearchBy(offset) { it.start }.let { if (it >= 0) it else -it - 2 }
        val first = lineAt(span.start)
        val last = lineAt((span.end - 1).coerceAtLeast(span.start))
        return patchCandidate(lines, first.toLong() + 1, last.toLong() + 1, span.start - lines[first].start + 1)
    }
}

private fun wholeLineMatches(lines: List<PatchLine>, old: String): List<MatchSpan> {
    val profiles: List<(String) -> String> = listOf(
        { it.replace(trimSpaceEnd, "") },
        { it.replace(trimSpace, "").replace(trimSpaceEnd, "") },
        { text -> buildString {
            for (char in text.replace(trimSpace, "").replace(trimSpaceEnd, "")) append(punctuation[char] ?: char.toString())
        } },
    )
    val eligible = if (lines.lastOrNull()?.text == "" && !old.endsWith('\n')) lines.dropLast(1) else lines
    val oldLines = old.split('\n')
    for (project in profiles) {
        val expected = oldLines.map(project)
        val actual = eligible.map { project(it.text) }
        val matches = buildList {
            for (i in 0..(eligible.size - expected.size)) {
                if (expected.indices.all { expected[it] == actual[i + it] }) {
                    add(MatchSpan(eligible[i].start, eligible[i + expected.lastIndex].end))
                    if (size > MAX_PATCH_CANDIDATES) break
                }
            }
        }
        if (matches.isNotEmpty()) return matches
    }
    return emptyList()
}

private fun patchQuotes(content: String, lines: List<PatchLine>, edits: List<JsonObject>, path: String): PatchedText {
    val view = QuoteView(lines)
    val quotes = edits.mapIndexed { index, edit ->
        val old = requireNotNull(edit["oldString"].patchString()).replace(lineEnding, "\n")
        val new = requireNotNull(edit["newString"].patchString())
        var matches = view.exactMatches(old)
        val numbered = numberedPatchQuote(old)
        if (numbered != null) {
            val (first, quoted) = numbered
            val from = first - 1
            val to = from.toLong() + quoted.lastIndex
            if (to < lines.size && quoted.indices.all { quoted[it] == lines[from + it].text }) {
                matches = matches + MatchSpan(lines[from].start, lines[to.toInt()].end)
            } else if (matches.singleOrNull()?.let { it.start == lines.getOrNull(from)?.start && it.end == lines.getOrNull(to.toInt())?.end } != true) {
                throw PatchFailure(patchIssue("missing_block_match", "The quoted lines differ from the current file.", path, editIndex = index) {
                    put("expected", clip(old))
                    put("candidates", JsonArray(if (lines.isEmpty()) emptyList() else listOf(patchCandidate(lines, first.toLong(), to + 1))))
                })
            }
        }
        if (matches.isEmpty()) matches = wholeLineMatches(lines, old)
        if (matches.size != 1) {
            val ambiguous = matches.size > 1
            throw PatchFailure(patchIssue(
                if (ambiguous) "ambiguous_block_match" else "missing_block_match",
                if (ambiguous) "oldString matches more than one location." else "oldString was not found in the current file.",
                path, editIndex = index,
            ) {
                put("expected", clip(old))
                put("candidates", JsonArray(if (ambiguous) matches.take(MAX_PATCH_CANDIDATES).map(view::candidate) else nearbyCandidates(lines, old)))
                put("moreMatches", matches.size > MAX_PATCH_CANDIDATES)
            })
        }
        val (start, end) = matches.single()
        val separators = lineEnding.findAll(content.substring(start, end)).map { it.value }.toList()
        val defaultEnding = lines.firstOrNull { it.end >= start && it.ending.isNotEmpty() }?.ending
            ?: lines.firstOrNull { it.ending.isNotEmpty() }?.ending ?: "\n"
        val replacement = lineEnding.split(new)
        val text = if (replacement.size == separators.size + 1) buildString {
            replacement.forEachIndexed { i, part -> append(part).append(separators.getOrElse(i) { "" }) }
        } else replacement.joinToString(defaultEnding)
        PatchQuote(start, end, text, index)
    }
    val output = mergePatchQuotes(content, quotes) { a, b ->
        throw PatchFailure(patchIssue("conflicting_patch_edits", "These edits request different changes in the same place.", path, editIndex = maxOf(a, b)) {
            put("conflictingEditIndex", minOf(a, b))
        })
    }
    return PatchedText(output, JsonArray(edits.indices.map { i ->
        buildJsonObject { put("index", i); put("matchedBy", "old_string") }
    }))
}

private data class LineEdit(val index: Int, val start: Long, val end: Long?, val text: String) {
    val insert: Boolean get() = end == null
}

private fun patchLinePositions(lines: List<PatchLine>, edits: List<JsonObject>, path: String): PatchedText {
    val count = lines.size.toLong()
    val firstRange = mutableMapOf<Triple<Long, Long, String>, Int>()
    val unique = mutableListOf<LineEdit>()
    val aliases = edits.mapIndexed { i, edit ->
        val end = edit["endLine"].patchLineNumber()
        val start = requireNotNull(edit[if (end == null) "insertAtLine" else "startLine"].patchLineNumber())
        val text = requireNotNull(edit["newString"].patchString())
        val index = if (end == null) i else firstRange.getOrPut(Triple(start, end, text)) { i }
        if (i == index) unique.add(LineEdit(i, start, end, text))
        index
    }
    val failures = arrayOfNulls<JsonObject>(edits.size)
    fun fail(edit: LineEdit, code: String, message: String, suggestion: String, other: LineEdit? = null) {
        failures[edit.index] = patchIssue(code, message, path, editIndex = edit.index) {
            put("suggestion", suggestion)
            if (other != null) put("conflictingEditIndex", other.index)
        }
    }
    for (edit in unique) {
        val (_, start, end, text) = edit
        if (end == null) {
            if (start > count + 1) fail(edit, "insert_line_out_of_bounds", "Insert line $start is outside the file.",
                "Read the current file again. This file has $count lines, so valid insertAtLine values are 1-${count + 1}.")
            else if (text.isEmpty()) fail(edit, "no_changes", "No changes to make.", "Provide non-empty newString text to insert.")
        } else if (end < start) {
            fail(edit, "invalid_line_range", "endLine must be greater than or equal to startLine.", "Use an inclusive line range from the latest Read result.")
        } else if (end > count) {
            fail(edit, "line_range_out_of_bounds", "Line range $start-$end is outside the file.", "Read the current file again. This file has $count lines.")
        }
    }
    val ranges = unique.filterNot { it.insert }.sortedWith(compareBy<LineEdit> { it.start }.thenBy { it.end })
    for ((sortedIndex, edit) in ranges.withIndex()) {
        val previous = ranges.getOrNull(sortedIndex - 1) ?: continue
        if (failures[edit.index] == null && failures[previous.index] == null && edit.start <= requireNotNull(previous.end)) {
            val suggestion = "Merge overlapping line edits into one larger startLine/endLine replacement."
            fail(previous, "overlapping_line_ranges", "Line range ${previous.start}-${previous.end} overlaps ${edit.start}-${edit.end}.", suggestion, edit)
            fail(edit, "overlapping_line_ranges", "Line range ${edit.start}-${edit.end} overlaps ${previous.start}-${previous.end}.", suggestion, previous)
        }
    }
    for (insert in unique.filter { it.insert }) {
        if (failures[insert.index] != null) continue
        val range = ranges.firstOrNull { failures[it.index] == null && it.start < insert.start && insert.start <= requireNotNull(it.end) } ?: continue
        val message = "Insert line ${insert.start} falls inside replaced line range ${range.start}-${range.end}."
        val suggestion = "Merge the insertion into that startLine/endLine replacement, or insert at the range start/end boundary."
        fail(insert, "insert_inside_line_range", message, suggestion, range)
        fail(range, "insert_inside_line_range", message, suggestion, insert)
    }
    failures.firstNotNullOfOrNull { it }?.let { throw PatchFailure(it) }

    val terminalEnding = if (lines.lastOrNull()?.text == "") lines.getOrNull(lines.lastIndex - 1)?.ending.orEmpty() else ""
    val defaultEnding = lines.firstOrNull { it.ending.isNotEmpty() }?.ending ?: "\n"
    val keepTerminalLine = terminalEnding.isNotEmpty() && ranges.none { it.end == count }
    val ordered = unique.sortedWith(compareBy<LineEdit> { it.start }.thenBy { !it.insert }.thenBy { it.index })
    val next = mutableListOf<PatchLine>()
    val results = arrayOfNulls<JsonObject>(edits.size)
    var cursor = 0
    for (edit in ordered) {
        val anchor = (edit.start - 1).toInt()
        val start = if (edit.insert && keepTerminalLine) minOf(anchor, lines.lastIndex) else anchor
        val end = edit.end?.toInt() ?: start
        while (cursor < start) next.add(lines[cursor++])
        val replacement = patchLines(edit.text).toMutableList()
        val previewStart = next.size + 1
        if (replacement.isNotEmpty()) {
            val adjacentEnding = lines.getOrNull((if (edit.insert) start else end) - 1)?.ending.orEmpty()
            val ending = adjacentEnding.ifEmpty { lines.getOrNull(start)?.ending.orEmpty() }.ifEmpty { defaultEnding }
            replacement[replacement.lastIndex] = replacement.last().copy(ending = ending)
        }
        next.addAll(replacement)
        cursor = maxOf(cursor, end)
        results[edit.index] = buildJsonObject {
            put("ok", true)
            if (edit.insert) put("insertAtLine", edit.start) else {
                put("startLine", edit.start)
                put("endLine", requireNotNull(edit.end))
            }
            put("previewStartLine", if (replacement.isEmpty()) JsonNull else JsonPrimitive(previewStart))
            put("previewEndLine", if (replacement.isEmpty()) JsonNull else JsonPrimitive(next.size))
            // The replaced lines exist only in the pre-edit file; numbers are original coordinates.
            if (!edit.insert) put("oldPreview", linePreview(lines.subList(anchor, end), edit.start.toInt()))
            put("newPreview", linePreview(replacement, previewStart))
        }
    }
    if (keepTerminalLine && next.isEmpty() && cursor == lines.lastIndex) next.add(PatchLine("", 0, terminalEnding))
    next.addAll(lines.subList(cursor, lines.size))
    val output = buildString {
        next.forEachIndexed { i, line ->
            append(line.text)
            if (i < next.lastIndex) append(line.ending.ifEmpty { defaultEnding })
        }
    }
    return PatchedText(output, JsonArray(aliases.mapIndexed { index, original ->
        JsonObject(requireNotNull(results[original]) + ("index" to JsonPrimitive(index)))
    }))
}

private fun linePreview(lines: List<PatchLine>, start: Int): String =
    PatchPreview.format(lines.map(PatchLine::text), start)

/** Bounded, numbered excerpt of the lines an edit replaced (oldPreview) or wrote (newPreview).
 * Clients read it back through [parse]; the wire format lives only here. */
object PatchPreview {
    private const val MORE = "..."
    private val row = Regex("([0-9]+): (.*)")

    data class Row(val line: Int, val text: String)
    data class Excerpt(val rows: List<Row>, val truncated: Boolean)

    internal fun format(lines: List<String>, start: Int): String {
        val preview = lines.take(PREVIEW_LINES).mapIndexed { i, line -> "${start + i}: ${line.take(PREVIEW_CHARS)}" }
            .joinToString("\n") + if (lines.size > PREVIEW_LINES) "\n$MORE" else ""
        return if (preview.length <= PREVIEW_CHARS) preview else preview.take(PREVIEW_CHARS - MORE.length) + MORE
    }

    /** Null when [text] is not this format. A clipped tail is reported as truncated, never as file text. */
    fun parse(text: String): Excerpt? {
        if (text.isEmpty()) return Excerpt(emptyList(), false)
        val clipped = text.length == PREVIEW_CHARS && text.endsWith(MORE)
        val parts = (if (clipped) text.dropLast(MORE.length) else text).split('\n')
        val rows = mutableListOf<Row>()
        var truncated = clipped
        for ((i, line) in parts.withIndex()) {
            val match = row.matchEntire(line)
            when {
                match != null -> rows += Row(match.groupValues[1].toIntOrNull() ?: return null, match.groupValues[2])
                line == MORE && i == parts.lastIndex && rows.isNotEmpty() -> truncated = true
                // The character cap can cut the last row inside its line number.
                clipped && i == parts.lastIndex && rows.isNotEmpty() -> Unit
                else -> return null
            }
        }
        return Excerpt(rows, truncated)
    }
}
