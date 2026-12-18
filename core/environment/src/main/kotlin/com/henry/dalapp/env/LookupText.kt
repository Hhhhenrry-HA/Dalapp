package com.henry.dalapp.env

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val SEARCH_EXCERPT_CHARS = 400

// Same line breaks and numbering as LittleWhiteBox's Read and patch quotes.
// Row bounds refer to one normalized snapshot and avoid allocating a list for every line.
internal class LookupText(source: String) {
    val text = source.replace("\r\n", "\n").replace('\r', '\n')

    internal data class Row(val number: Int, val start: Int, val end: Int)

    fun rows(): Sequence<Row> = generateSequence(text.takeIf { it.isNotEmpty() }?.let { first() }, ::after)
    fun first(): Row = Row(1, 0, nextEnd(0))
    fun last(total: Int): Row = Row(total, text.lastIndexOf('\n') + 1, text.length)
    fun after(row: Row): Row? = if (row.end >= text.length) null else Row(row.number + 1, row.end + 1, nextEnd(row.end + 1))
    fun before(row: Row): Row? {
        if (row.start == 0) return null
        val end = row.start - 1
        return Row(row.number - 1, text.lastIndexOf('\n', end - 1) + 1, end)
    }

    fun excerpt(row: Row): String {
        if (row.end - row.start <= SEARCH_EXCERPT_CHARS) return text.substring(row.start, row.end)
        return text.substring(row.start, floorBoundary(row.start + SEARCH_EXCERPT_CHARS - 1)) + "…"
    }

    fun context(row: Row, count: Int): String {
        var first = row
        repeat(count) { before(first)?.let { first = it } }
        return generateSequence(first, ::after).takeWhile { it.number <= row.number + count }.joinToString("\n") {
            "${if (it == row) '>' else ' '} ${it.number}: ${excerpt(it)}"
        }
    }

    fun isBoundary(position: Int): Boolean =
        position == 0 || position == text.length || !text[position].isLowSurrogate()

    fun floorBoundary(position: Int): Int = if (isBoundary(position)) position else position - 1
    fun ceilBoundary(position: Int): Int = if (isBoundary(position)) position else position + 1

    private fun nextEnd(start: Int) = text.indexOf('\n', start).let { if (it < 0) text.length else it }
}

private data class Fragment(val row: LookupText.Row, val begin: Int, val end: Int)

internal suspend fun lookupReadText(path: String, raw: String, bytes: Int, args: JsonObject): JsonObject {
    val coroutine = currentCoroutineContext()
    val source = LookupText(raw)
    val total = if (source.text.isEmpty()) 0 else {
        var lines = 1
        source.text.forEachIndexed { index, char ->
            if (index % 4096 == 0) coroutine.ensureActive()
            if (char == '\n') lines++
        }
        lines
    }
    val offset = args.lookupInt("offset", 1)
    val limit = args.lookupInt("limit", LOOKUP_READ_LIMIT, LOOKUP_READ_LIMIT)
    val column = args.lookupInt("column", 1)
    val endColumn = args.lookupInt("endColumn", 0)
    val tail = args.lookupInt("tail", 0, LOOKUP_READ_LIMIT)
    if (offset > total.coerceAtLeast(1)) return lookupError("read_offset_out_of_range", path, "Offset is past the last line.") {
        put("lineCount", total)
        put("offset", offset)
    }
    if (endColumn > 0 && ("column" in args || ("limit" in args && limit != 1))) {
        return lookupError("read_column_range_conflict", path, "Use endColumn without column and with limit 1.")
    }

    val backwards = tail > 0 || endColumn > 0
    val width = total.toString().length
    val selected = ArrayDeque<Fragment>()
    var limited = false
    if (total > 0) {
        val first = if (tail > 0) source.last(total) else {
            var row = source.first()
            while (row.number < offset) {
                coroutine.ensureActive()
                row = checkNotNull(source.after(row))
            }
            row
        }
        val count = if (tail > 0) tail else if (endColumn > 0) 1 else limit
        var row: LookupText.Row? = first
        var budget = LOOKUP_CHAR_BUDGET
        while (row != null && selected.size < count) {
            coroutine.ensureActive()
            val current = row
            val length = current.end - current.start
            val startColumn = if (selected.isEmpty()) column else 1
            val stopColumn = if (endColumn > 0) endColumn else length
            if (startColumn > length.coerceAtLeast(1) || stopColumn > length ||
                !source.isBoundary(current.start + startColumn - 1) || !source.isBoundary(current.start + stopColumn)) {
                return lookupError("read_column_out_of_range", path, "Column is outside the line or divides a Unicode character.") {
                    put("offset", current.number)
                    put("lineLength", length)
                }
            }
            val begin = current.start + startColumn - 1
            val end = current.start + stopColumn
            val room = budget - width - 1 - if (selected.isEmpty()) 0 else 1
            val fits = end - begin <= room
            if (!fits && selected.isNotEmpty()) {
                limited = true
                break
            }
            val fragment = when {
                fits -> Fragment(current, begin, end)
                backwards -> Fragment(current, source.ceilBoundary(end - room), end)
                else -> Fragment(current, begin, source.floorBoundary(begin + room))
            }
            if (backwards) selected.addFirst(fragment) else selected.addLast(fragment)
            budget -= width + 1 + fragment.end - fragment.begin + if (selected.size == 1) 0 else 1
            if (!fits) {
                limited = true
                break
            }
            row = if (backwards) source.before(current) else source.after(current)
        }
    } else if (column > 1 || endColumn > 0) {
        return lookupError("read_column_out_of_range", path, "The file has no text columns.") { put("lineLength", 0) }
    }

    val first = selected.firstOrNull()
    val last = selected.lastOrNull()
    val nextLine = last?.let { if (it.end < it.row.end) it.row.number else (it.row.number + 1).takeIf { n -> n <= total } }
    val nextColumn = last?.let { if (it.end < it.row.end) it.end - it.row.start + 1 else nextLine?.let { 1 } }
    val previousLine = first?.let { if (it.begin > it.row.start) it.row.number else (it.row.number - 1).takeIf { n -> n > 0 } }
    val previousColumn = first?.let { if (it.begin > it.row.start) it.begin - it.row.start else null }
    val content = selected.joinToString("\n") {
        it.row.number.toString().padStart(width) + '\t' + source.text.substring(it.begin, it.end)
    }
    return buildJsonObject {
        put("ok", true)
        put("path", path)
        put("type", "file")
        put("sizeBytes", bytes)
        put("totalLines", total)
        put("startLine", first?.row?.number ?: 0)
        put("endLine", last?.row?.number ?: 0)
        put("column", first?.let { it.begin - it.row.start + 1 } ?: 1)
        put("endColumn", last?.let { it.end - it.row.start } ?: 0)
        put("returnedLines", selected.size)
        put("hasMoreBefore", previousLine != null)
        put("hasMoreAfter", nextLine != null)
        put("nextOffset", nextLine?.let { JsonPrimitive(it) } ?: JsonNull)
        put("nextColumn", nextColumn?.let { JsonPrimitive(it) } ?: JsonNull)
        put("previousOffset", previousLine?.let { JsonPrimitive(it) } ?: JsonNull)
        put("previousEndColumn", previousColumn?.let { JsonPrimitive(it) } ?: JsonNull)
        val truncated = limited || nextLine != null || previousLine != null
        val autoChunked = limited && listOf("offset", "limit", "tail", "column", "endColumn").none { it in args }
        put("truncated", truncated)
        put("autoChunked", autoChunked)
        put("charLimited", limited)
        put("limitReason", when {
            autoChunked -> JsonPrimitive("auto_chunked")
            limited -> JsonPrimitive("output_budget")
            truncated -> JsonPrimitive("requested_range")
            else -> JsonNull
        })
        put("contentFormat", "numbered_lines")
        put("content", content)
    }
}
