package com.henry.dalapp.env

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Old/new rows for a file tool, built only from the recorded request and the prepared preview or
 * receipt. Every client (desktop approval and reading pane, phone approval and step details)
 * draws this one projection; none of them re-derive a diff.
 */
enum class DiffRowKind { CONTEXT, REMOVED, ADDED }

data class DiffRow(val kind: DiffRowKind, val text: String, val oldLine: Int? = null, val newLine: Int? = null)

/** Why a section is not the whole change. Clients turn each into their own wording. */
enum class DiffGap {
    /** The old side is the bounded excerpt recorded during preparation. */
    OLD_EXCERPT,
    /** The replaced lines were not recorded (no prepared preview or receipt for this edit). */
    OLD_NOT_RECORDED,
    /** The whole previous file is replaced and its text is not part of the record. */
    PREVIOUS_CONTENT_NOT_SHOWN,
    /** Rows beyond [FileDiff.MAX_ROWS] were dropped. */
    ROWS_CAPPED,
    /** At least one row is longer than [FileDiff.MAX_ROW_CHARS] and was clipped. */
    ROW_CLIPPED,
}

data class FileDiff(val change: FileChange, val hunks: List<List<DiffRow>>, val gaps: Set<DiffGap>) {
    companion object {
        const val MAX_ROWS = 1_000
        const val MAX_ROW_CHARS = 2_000
        /** Rows a compact view shows before folding the rest. */
        const val PREVIEW_ROWS = 12
    }
}

/** [snapshot] is the prepared preview or the receipt; both use the mutation receipt shape. */
fun fileDiffs(name: String, args: JsonObject?, snapshot: JsonObject? = null): List<FileDiff> = when (name) {
    ToolNames.APPLY_PATCH -> args?.let { patchDiffs(it, snapshot) }.orEmpty()
    ToolNames.WRITE -> listOfNotNull(args?.let { writeDiff(it, snapshot) })
    else -> emptyList()
}

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
private fun JsonObject.objects(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
private fun String.diffPathKey() = replace('\\', '/')

private fun writeDiff(args: JsonObject, snapshot: JsonObject?): FileDiff? {
    val path = snapshot?.text("path") ?: args.text("path") ?: return null
    val content = args.text("content") ?: return null
    val created = snapshot?.get("created") == JsonPrimitive(true)
    val rows = DiffRows()
    rows.added(lines(content), 1)
    val gaps = rows.gaps.toMutableSet()
    if (!created) gaps += DiffGap.PREVIOUS_CONTENT_NOT_SHOWN
    return FileDiff(FileChange(if (created) FileEffect.CREATE else FileEffect.WRITE, path), rows.hunks(), gaps)
}

private fun patchDiffs(args: JsonObject, snapshot: JsonObject?): List<FileDiff> {
    val updates = snapshot?.objects("changes").orEmpty().filter { it.text("action") == "update" }
    return args.objects("files").mapNotNull { file ->
        val path = file.text("path") ?: return@mapNotNull null
        val destination = file.text("moveTo")
        val content = file.text("content")
        val edits = file.objects("edits")
        when {
            content != null -> {
                val rows = DiffRows()
                rows.added(lines(content), 1)
                FileDiff(FileChange(FileEffect.CREATE, path), rows.hunks(), rows.gaps)
            }
            // Deletes and plain moves carry no text; their path labels already describe them.
            edits.isEmpty() -> null
            else -> {
                val target = destination ?: path
                // Receipt paths are normalized by the workspace; a model may still write Windows separators.
                // Compare by separator only: anything else that differs leaves the old side unknown.
                val key = target.diffPathKey()
                val results = updates.firstOrNull { it.text("path")?.diffPathKey() == key }?.objects("edits").orEmpty()
                    .associateBy { it.int("index") }
                val rows = DiffRows()
                edits.forEachIndexed { index, edit -> rows.edit(edit, results[index]) }
                // Same target as fileApprovalPreview: a move is its own change; the edits land at the destination.
                FileDiff(FileChange(FileEffect.UPDATE, target), rows.hunks(), rows.gaps)
            }
        }
    }
}

private class DiffRows {
    private val hunks = mutableListOf<List<DiffRow>>()
    private var count = 0
    val gaps = mutableSetOf<DiffGap>()

    fun hunks(): List<List<DiffRow>> = hunks.filter { it.isNotEmpty() }

    fun added(lines: List<String>, start: Int?) = add(lines.mapIndexed { i, line -> DiffRow(DiffRowKind.ADDED, line, newLine = start?.plus(i)) })

    fun edit(edit: JsonObject, result: JsonObject?) {
        val new = lines(edit.text("newString") ?: return)
        val newStart = result?.int("previewStartLine")
        val old = edit.text("oldString")
        when {
            old != null -> {
                val numbered = numberedPatchQuote(old)
                val oldLines = numbered?.second ?: lines(old)
                add(compare(oldLines, numbered?.first, new, null))
            }
            "insertAtLine" in edit -> added(new, newStart)
            else -> {
                val excerpt = result?.text("oldPreview")?.let(PatchPreview::parse)
                if (excerpt == null) gaps += DiffGap.OLD_NOT_RECORDED
                if (excerpt == null || excerpt.truncated) {
                    if (excerpt != null) gaps += DiffGap.OLD_EXCERPT
                    // A partial old side cannot be aligned with the new text.
                    add(excerpt?.rows.orEmpty().map { DiffRow(DiffRowKind.REMOVED, it.text, oldLine = it.line) } +
                        new.mapIndexed { i, line -> DiffRow(DiffRowKind.ADDED, line, newLine = newStart?.plus(i)) })
                } else {
                    add(compare(excerpt.rows.map { it.text }, excerpt.rows.firstOrNull()?.line ?: edit.int("startLine"), new, newStart))
                }
            }
        }
    }

    private fun add(rows: List<DiffRow>) {
        val room = FileDiff.MAX_ROWS - count
        if (rows.size > room) gaps += DiffGap.ROWS_CAPPED
        val kept = rows.take(room.coerceAtLeast(0)).map { row ->
            if (row.text.length <= FileDiff.MAX_ROW_CHARS) row else {
                gaps += DiffGap.ROW_CLIPPED
                row.copy(text = row.text.take(FileDiff.MAX_ROW_CHARS))
            }
        }
        count += kept.size
        hunks += kept
    }
}

/** At most MAX_ROWS + 1 lines are split, so a large write never builds a full line list. */
private fun lines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val rows = text.lineSequence().take(FileDiff.MAX_ROWS + 2).toMutableList()
    if (rows.size > 1 && rows.size <= FileDiff.MAX_ROWS + 1 && rows.last().isEmpty()) rows.removeAt(rows.lastIndex)
    return rows
}

private const val MAX_COMPARE_CELLS = 160_000

/** Common lines become context; the rest is removed-then-added per region. Bounded: larger
 * middles than [MAX_COMPARE_CELLS] skip alignment and show every middle line as replaced. */
internal fun compare(old: List<String>, oldStart: Int?, new: List<String>, newStart: Int?): List<DiffRow> {
    var prefix = 0
    while (prefix < old.size && prefix < new.size && old[prefix] == new[prefix]) prefix++
    var suffix = 0
    while (suffix < old.size - prefix && suffix < new.size - prefix && old[old.size - 1 - suffix] == new[new.size - 1 - suffix]) suffix++
    val a = old.subList(prefix, old.size - suffix)
    val b = new.subList(prefix, new.size - suffix)
    val rows = mutableListOf<DiffRow>()
    fun context(i: Int, j: Int) { rows += DiffRow(DiffRowKind.CONTEXT, old[i], oldStart?.plus(i), newStart?.plus(j)) }
    fun removed(i: Int) { rows += DiffRow(DiffRowKind.REMOVED, old[i], oldLine = oldStart?.plus(i)) }
    fun added(j: Int) { rows += DiffRow(DiffRowKind.ADDED, new[j], newLine = newStart?.plus(j)) }
    for (i in 0 until prefix) context(i, i)
    if (a.isNotEmpty() && b.isNotEmpty() && a.size.toLong() * b.size <= MAX_COMPARE_CELLS) {
        // Longest common subsequence over the changed middle.
        val table = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) for (j in b.indices.reversed()) {
            table[i][j] = if (a[i] == b[j]) table[i + 1][j + 1] + 1 else maxOf(table[i + 1][j], table[i][j + 1])
        }
        var i = 0
        var j = 0
        val removedRun = mutableListOf<Int>()
        val addedRun = mutableListOf<Int>()
        fun flush() {
            removedRun.forEach { removed(prefix + it) }
            addedRun.forEach { added(prefix + it) }
            removedRun.clear(); addedRun.clear()
        }
        while (i < a.size || j < b.size) {
            when {
                i < a.size && j < b.size && a[i] == b[j] -> { flush(); context(prefix + i, prefix + j); i++; j++ }
                j >= b.size || (i < a.size && table[i + 1][j] >= table[i][j + 1]) -> removedRun += i++
                else -> addedRun += j++
            }
        }
        flush()
    } else {
        for (i in a.indices) removed(prefix + i)
        for (j in b.indices) added(prefix + j)
    }
    for (k in 0 until suffix) context(old.size - suffix + k, new.size - suffix + k)
    return rows
}

/** One drawn line: [marker] is ' ', '-' or '+'; numbers are blank when unknown. */
data class DiffLine(val kind: DiffRowKind, val marker: Char, val oldNumber: String, val newNumber: String, val text: String)

/** [hunks] are the visible rows per hunk; [folded] rows remain behind an expand action. */
data class DiffView(val hunks: List<List<DiffLine>>, val folded: Int)

/** Pure layout shared by Swing and Compose: number gutters padded to one width, rows past [limit] folded. */
fun FileDiff.view(limit: Int = Int.MAX_VALUE): DiffView {
    val width = hunks.asSequence().flatten().flatMap { sequenceOf(it.oldLine, it.newLine) }.filterNotNull()
        .maxOrNull()?.toString()?.length ?: 0
    fun number(value: Int?) = (value?.toString() ?: "").padStart(width)
    var left = limit
    var folded = 0
    val visible = hunks.mapNotNull { hunk ->
        val shown = hunk.take(left.coerceAtLeast(0))
        folded += hunk.size - shown.size
        left -= shown.size
        shown.takeIf { it.isNotEmpty() }?.map { row ->
            val marker = when (row.kind) { DiffRowKind.CONTEXT -> ' '; DiffRowKind.REMOVED -> '-'; DiffRowKind.ADDED -> '+' }
            DiffLine(row.kind, marker, number(row.oldLine), number(row.newLine), row.text)
        }
    }
    return DiffView(visible, folded)
}
