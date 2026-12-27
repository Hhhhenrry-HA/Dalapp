package com.henry.dalapp.env

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileDiffTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun kinds(diff: FileDiff) = diff.hunks.flatten().map { it.kind to it.text }
    private val C = DiffRowKind.CONTEXT
    private val R = DiffRowKind.REMOVED
    private val A = DiffRowKind.ADDED

    @Test fun quoteEditKeepsSharedLinesAsContextAndOrdersRemovalBeforeAddition() {
        val args = json("""{"files":[{"path":"a.kt","edits":[{"oldString":"fun a() {\n  old()\n}\n","newString":"fun a() {\n  new()\n  more()\n}\n"}]}]}""")
        val diff = fileDiffs(ToolNames.APPLY_PATCH, args).single()
        assertEquals(FileChange(FileEffect.UPDATE, "a.kt"), diff.change)
        assertEquals(listOf(C to "fun a() {", R to "  old()", A to "  new()", A to "  more()", C to "}"), kinds(diff))
        assertTrue(diff.gaps.isEmpty())
    }

    @Test fun numberedQuoteCarriesItsOriginalLineNumbers() {
        val args = json("""{"files":[{"path":"a.md","edits":[{"oldString":"  7\tkeep\n  8\tdrop","newString":"keep\nadd"}]}]}""")
        val rows = fileDiffs(ToolNames.APPLY_PATCH, args).single().hunks.single()
        assertEquals(listOf(7, 8, null), rows.map { it.oldLine })
        assertEquals(listOf(C to "keep", R to "drop", A to "add"), rows.map { it.kind to it.text })
    }

    @Test fun rangeEditUsesThePreparedOldExcerptAndFinalCoordinates() {
        val content = "one\ntwo\nthree\nfour\n"
        val edits = listOf(json("""{"startLine":2,"endLine":3,"newString":"two\nTHREE"}"""))
        val results = patchText(content, edits, "a.md").results
        val args = json("""{"files":[{"path":"a.md","edits":[{"startLine":2,"endLine":3,"newString":"two\nTHREE"}]}]}""")
        val preview = json("""{"changes":[{"action":"update","path":"a.md","edits":$results}]}""")
        val rows = fileDiffs(ToolNames.APPLY_PATCH, args, preview).single().hunks.single()
        assertEquals(listOf(C to "two", R to "three", A to "THREE"), rows.map { it.kind to it.text })
        assertEquals(listOf(2, 3, null), rows.map { it.oldLine })
        assertEquals(listOf(2, null, 3), rows.map { it.newLine })

        // Without the prepared record the old side is never invented.
        val unknown = fileDiffs(ToolNames.APPLY_PATCH, args).single()
        assertEquals(listOf(A to "two", A to "THREE"), kinds(unknown))
        assertEquals(setOf(DiffGap.OLD_NOT_RECORDED), unknown.gaps)
    }

    @Test fun windowsSeparatorsStillFindTheNormalizedReceiptRecord() {
        val edits = listOf(json("""{"startLine":2,"endLine":2,"newString":"TWO"}"""))
        val results = patchText("one\ntwo\n", edits, "docs/a.md").results
        val args = json("""{"files":[{"path":"docs\\a.md","edits":[{"startLine":2,"endLine":2,"newString":"TWO"}]}]}""")
        val receipt = json("""{"changes":[{"action":"update","path":"docs/a.md","edits":$results}]}""")
        val diff = fileDiffs(ToolNames.APPLY_PATCH, args, receipt).single()
        assertEquals(listOf(R to "two", A to "TWO"), kinds(diff))
        assertTrue(diff.gaps.isEmpty())
    }

    @Test fun truncatedOldExcerptIsShownAsAnExcerptWithoutAlignment() {
        val content = (1..30).joinToString("\n") { "row $it" }
        val newText = (2..29).joinToString("\n") { "row $it" }
        val edit = json("""{"startLine":2,"endLine":29,"newString":${JsonPrimitive(newText)}}""")
        val results = patchText(content, listOf(edit), "a.md").results
        val args = JsonObject(mapOf("files" to Json.parseToJsonElement("""[{"path":"a.md","edits":[$edit]}]""")))
        val diff = fileDiffs(ToolNames.APPLY_PATCH, args, json("""{"changes":[{"action":"update","path":"a.md","edits":$results}]}""")).single()
        assertEquals(setOf(DiffGap.OLD_EXCERPT), diff.gaps)
        val rows = diff.hunks.single()
        assertTrue(rows.none { it.kind == C })
        assertEquals(28, rows.count { it.kind == A })
        assertTrue(rows.count { it.kind == R } in 1..8)
    }

    @Test fun writesShowTheirTextDeletesAndMovesHaveNoSectionAndBoundsAreReportedAsGaps() {
        val create = fileDiffs(ToolNames.WRITE, json("""{"path":"n.md","content":"a\nb\n"}"""), json("""{"path":"n.md","created":true}""")).single()
        assertEquals(FileChange(FileEffect.CREATE, "n.md"), create.change)
        assertEquals(listOf(A to "a", A to "b"), kinds(create))
        assertTrue(create.gaps.isEmpty())
        val overwrite = fileDiffs(ToolNames.WRITE, json("""{"path":"n.md","content":"a"}"""), json("""{"path":"n.md","created":false,"overwritten":true}""")).single()
        assertEquals(setOf(DiffGap.PREVIOUS_CONTENT_NOT_SHOWN), overwrite.gaps)
        assertTrue(fileDiffs(ToolNames.APPLY_PATCH, json("""{"files":[{"path":"d.md","delete":true},{"path":"a","moveTo":"b"}]}""")).isEmpty())

        val huge = (1..5_000).joinToString("\n") { "x".repeat(if (it == 1) FileDiff.MAX_ROW_CHARS + 5 else 1) }
        val capped = fileDiffs(ToolNames.WRITE, JsonObject(mapOf("path" to JsonPrimitive("big"),
            "content" to JsonPrimitive(huge)))).single()
        assertEquals(FileDiff.MAX_ROWS, capped.hunks.flatten().size)
        assertTrue(capped.hunks.flatten().all { it.text.length <= FileDiff.MAX_ROW_CHARS })
        assertTrue(setOf(DiffGap.ROWS_CAPPED, DiffGap.ROW_CLIPPED, DiffGap.PREVIOUS_CONTENT_NOT_SHOWN).all { it in capped.gaps })
        assertTrue(fileDiffs(ToolNames.SHELL, json("""{"command":"dir"}""")).isEmpty())
    }

    @Test fun editedMoveDrawsTheDestinationUpdateThatTheApprovalSummaryLists() {
        // Clients drop a summary line when a comparison for the same change is drawn.
        val args = json("""{"files":[{"path":"a.md","moveTo":"b.md","edits":[{"oldString":"x","newString":"y"}]}]}""")
        val diff = fileDiffs(ToolNames.APPLY_PATCH, args).single()
        val changes = fileApprovalPreview(ToolNames.APPLY_PATCH, args)!!.changes
        assertEquals(FileChange(FileEffect.UPDATE, "b.md"), diff.change)
        assertEquals(listOf(FileChange(FileEffect.MOVE, "a.md", "b.md")), changes - diff.change)
    }

    @Test fun viewFoldsPastTheLimitAndAlignsNumberGutters() {
        val rows = compare(listOf("a", "b"), 9, listOf("a", "c"), 9)
        val diff = FileDiff(FileChange(FileEffect.UPDATE, "x"), listOf(rows, rows), emptySet())
        val view = diff.view(limit = 4)
        assertEquals(listOf(3, 1), view.hunks.map { it.size })
        assertEquals(2, view.folded)
        assertEquals(listOf(' ', '-', '+'), view.hunks.first().map { it.marker })
        assertEquals(listOf(" 9", "10", "  "), view.hunks.first().map { it.oldNumber })
        assertEquals(6, diff.view().hunks.flatten().size)
    }
}
