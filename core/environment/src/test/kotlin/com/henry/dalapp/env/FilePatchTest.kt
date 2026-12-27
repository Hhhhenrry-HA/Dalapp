package com.henry.dalapp.env

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilePatchTest {
    private val path = "notes/demo.md"

    @Test
    fun parsesAddDeleteMoveAndEditAndLeavesPathSafetyToCaller() {
        val operations = parseFilePatches(objectOf(
            """{"scope":"workspace","files":[
              {"path":" notes/empty.md ","content":""}, {"path":"obsolete.md","delete":true},
              {"path":"a.md","moveTo":" a/new.md "}, {"path":"b.md","moveTo":"c.md","edits":[{"oldString":"before","newString":"after"}]},
              {"path":"d.md","edits":[{"startLine":1.0,"endLine":1e0,"newString":""},{"insertAtLine":2,"newString":"x"}]}
            ]}""",
        ))
        assertEquals(FilePatch(" notes/empty.md ", "", false, null, emptyList()), operations[0])
        assertEquals(FilePatch("obsolete.md", null, true, null, emptyList()), operations[1])
        assertEquals(FilePatch("a.md", null, false, " a/new.md ", emptyList()), operations[2])
        assertEquals("c.md", operations[3].moveTo)
        assertEquals(listOf(quote("before", "after")), operations[3].edits)
        assertEquals("x", patchText("before", operations[4].edits, "d.md").content)
    }

    @Test
    fun rejectsUnknownAndIncompatibleFieldsWithOriginalIndices() {
        for (root in listOf("{}", """{"files":[]}""", """{"files":{},"scope":"workspace"}""",
            """{"files":[{"path":"a","content":""}],"scope":null}""", """{"files":[{"path":"a","content":""}],"patchText":"bad"}""")) {
            val issue = failure { parseFilePatches(objectOf(root)) }
            assertEquals("apply_patch_invalid_input", issue.string("code"))
            assertNull(issue["fileIndex"])
        }
        for (file in listOf("""{"delete":false}""", """{"delete":"true"}""", """{"content":null}""", """{"content":"","moveTo":"x"}""",
            """{"delete":true,"edits":[]}""", """{"moveTo":" "}""", """{"edits":[]}""", """{"edit":1}""")) {
            val issue = failure {
                parseFilePatches(objectOf("""{"files":[{"path":"ok","content":""},{"path":"$path",${file.removePrefix("{")}] }"""))
            }
            assertEquals("apply_patch_invalid_input", issue.string("code"))
            assertEquals(JsonPrimitive(1), issue["fileIndex"])
            assertEquals(path, issue.string("path"))
        }
        for (edit in listOf("null", """{"startLine":2,"newString":""}""", """{"startLine":1,"endLine":0,"newString":""}""",
            """{"oldString":"","newString":""}""", """{"oldString":"x","insertAtLine":2,"newString":""}""",
            """{"newString":true,"oldString":"x"}""", """{"insertAtLine":1.1,"newString":"x"}""",
            """{"insertAtLine":9007199254740992,"newString":"x"}""", """{"insertAtLine":"1","newString":"x"}""",
            """{"oldString":"x","newString":"y","replaceAll":true}""")) {
            val issue = failure {
                parseFilePatches(objectOf("""{"files":[{"path":"$path","edits":[{"oldString":"x","newString":"y"},$edit]}]}"""))
            }
            assertEquals("apply_patch_invalid_input", issue.string("code"))
            assertEquals(JsonPrimitive(0), issue["fileIndex"])
            assertEquals(JsonPrimitive(1), issue["editIndex"])
        }
        val mixed = failure { apply("x", quote("x", "y"), range(1, 1, "z")) }
        assertEquals("apply_patch_invalid_input", mixed.string("code"))
    }

    @Test
    fun literalSearchPrefersExactThenWholeLineProfilesAndPreservesOriginalEndings() {
        assertEquals("  const out = bar();  \r\n// end\n", apply("  const out = foo();  \r\n// end\n", quote("foo()", "bar()")).content)
        assertEquals("before first\r\nlast after\n", apply("before start\r\nfinish after\n", quote("start\rfinish", "first\nlast")).content)
        assertEquals("head\n  new\nend\n", apply("head\n  old  \n  tail  \nend\n", quote("old\ntail", "  new")).content)
        assertEquals("head\n  say(\"new\")\nend\n", apply("head\n  say(“old…”)\nend\n", quote("say(\"old...\")", "  say(\"new\")")).content)
        assertEquals("  say(“old…”)\nnew\n", apply("  say(“old…”)\nsay(\"old...\")\n", quote("say(\"old...\")", "new")).content)
        assertEquals("a\rb\nc\r\n", apply("x\ry\nz\r\n", quote("x\ny\nz", "a\nb\nc")).content)
        assertEquals("a\rb\rc\rend", apply("start\rfinish\rend", quote("start\nfinish", "a\nb\nc")).content)
        assertEquals("missing_block_match", failure { apply("", quote(" ", "new")) }.string("code"))
        assertEquals("missing_block_match", failure { apply("one\n", quote(" ", "new")) }.string("code"))
    }

    @Test
    fun numberedQuotesVerifyExactCurrentLinesIncludingTerminalBlank() {
        val rows = listOf("<section id=\"hud\">", "  <output>0</output>", "</section>",
            "<section id=\"bag\">", "  <output>0</output>", "</section>")
        val before = rows.joinToString("\r\n")
        assertEquals(5 to listOf(rows[4], rows[5]), numberedPatchQuote(" 5\t${rows[4]}\r6\t${rows[5]}"))
        assertEquals(2 to listOf(""), numberedPatchQuote("2\t"))
        assertNull(numberedPatchQuote("1\ta\n3\tb"))
        assertNull(numberedPatchQuote("0\ta"))
        val edit = quote("5\t${rows[4]}\n6\t${rows[5]}", "  <output>open</output>\n</section>")
        val after = apply(before, edit)
        assertEquals(before.replaceRange(before.lastIndexOf('0'), before.lastIndexOf('0') + 1, "open"), after.content)
        assertEquals("old_string", after.results[0].jsonObject.string("matchedBy"))
        assertEquals("x\r\nlast", apply("x\r\n", quote("2\t", "last")).content)
        assertEquals("bar", apply("1\tfoo", quote("1\tfoo", "bar")).content)
        assertEquals("missing_block_match", failure { apply("updated\n1\tfoo", quote("1\tfoo", "bar")) }.string("code"))
        val stale = failure { apply(before.replaceRange(before.lastIndexOf('0'), before.lastIndexOf('0') + 1, "9"), edit) }
        assertTrue(stale["candidates"]!!.jsonArray[0].jsonObject.string("content").contains("5\t  <output>9</output>"))
        val long = "x".repeat(3100)
        val clipped = failure { apply(long, quote("1\t${long.take(2000)}... (line truncated)", "wrong")) }
        assertEquals("missing_block_match", clipped.string("code"))
        assertEquals(JsonPrimitive(true), clipped["candidates"]!!.jsonArray[0].jsonObject["truncated"])
    }

    @Test
    fun ambiguousAndMissingQuotesExposeBoundedRecoveryWithoutWriting() {
        val issue = failure { apply("head\nx x\nend", quote("x", "new")) }
        assertEquals("ambiguous_block_match", issue.string("code"))
        val choices = issue["candidates"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(JsonPrimitive(1), JsonPrimitive(3)), choices.map { it["startColumn"] })
        assertTrue(choices.all { it["startLine"] == JsonPrimitive(2) })
        assertEquals("ambiguous_block_match", failure { apply("aaaa", quote("aaa", "new")) }.string("code"))
        val tooMany = failure { apply("x x x x x x", quote("x", "new")) }
        assertEquals(4, tooMany["candidates"]!!.jsonArray.size)
        assertEquals(JsonPrimitive(true), tooMany["moreMatches"])
        val current = "start\nbody oldTitle = false\nend"
        val missing = failure { apply(current, quote("oldTitle = true", "replace")) }
        assertEquals("missing_block_match", missing.string("code"))
        assertEquals("oldTitle = true", missing.string("expected"))
        assertEquals(JsonPrimitive(2), missing["candidates"]!!.jsonArray[0].jsonObject["startLine"])
        val conflict = patchConflictContext(current, listOf(quote("oldTitle = true", "replace")), path, "start\nbody oldTitle = true\nend")!!
        assertEquals("workspace_conflict", conflict.string("code"))
        assertEquals(JsonPrimitive(0), conflict["editIndex"])
        assertEquals(JsonPrimitive(2), conflict["candidates"]!!.jsonArray[0].jsonObject["startLine"])
        assertNull(patchConflictContext(current, listOf(quote("oldTitle = true", "replace")), path, null))
    }

    @Test
    fun lineEditsUseOriginalCoordinatesAndReturnFinalCoordinatesInInputOrder() {
        val changed = apply("one\ntwo\nthree\nfour\nfive\n", range(4, 5, "FOUR"), insert(2, "new\nlines"))
        assertEquals("one\nnew\nlines\ntwo\nthree\nFOUR\n", changed.content)
        val rangeResult = changed.results[0].jsonObject
        val insertResult = changed.results[1].jsonObject
        assertEquals(JsonPrimitive(6), rangeResult["previewStartLine"])
        assertEquals(JsonPrimitive(6), rangeResult["previewEndLine"])
        assertEquals(JsonPrimitive(4), rangeResult["startLine"])
        assertEquals(JsonPrimitive(2), insertResult["previewStartLine"])
        assertEquals(JsonPrimitive(3), insertResult["previewEndLine"])
        assertEquals("a\nx\ny\nB\nz\nc", apply("a\nb\nc", range(2, 2, "B"), insert(2, "x"), insert(2, "y"), insert(3, "z")).content)
        val duplicate = apply("a\r\nb\n", range(2, 2, "B"), range(2, 2, "B"))
        assertEquals("a\r\nB\n", duplicate.content)
        assertEquals(listOf(JsonPrimitive(0), JsonPrimitive(1)), duplicate.results.map { it.jsonObject["index"] })
    }

    @Test
    fun rangeEditsRecordTheReplacedLinesInOriginalCoordinatesWithinTheExcerptBound() {
        val changed = apply("one\ntwo\nthree\nfour\nfive\n", range(4, 5, "FOUR"), insert(2, "new"))
        val replaced = PatchPreview.parse(changed.results[0].jsonObject.string("oldPreview"))!!
        assertEquals(listOf(PatchPreview.Row(4, "four"), PatchPreview.Row(5, "five")), replaced.rows)
        assertFalse(replaced.truncated)
        assertNull(changed.results[1].jsonObject["oldPreview"]) // An insertion replaces nothing.

        val long = (1..20).joinToString("\n") { "line $it " + "x".repeat(60) }
        val bounded = apply(long, range(2, 19, "short")).results[0].jsonObject.string("oldPreview")
        assertTrue(bounded.length <= 240)
        val excerpt = PatchPreview.parse(bounded)!!
        assertTrue(excerpt.truncated)
        assertEquals(2, excerpt.rows.first().line)
        assertTrue(excerpt.rows.size < 18)
    }

    @Test
    fun lineEditsHonorMixedEndingsAndLogicalEof() {
        assertEquals("", apply("x", range(1, 1, "")).content)
        assertEquals("x", apply("", insert(1, "x")).content)
        assertEquals("x\nlast", apply("x", insert(2, "last")).content)
        assertEquals("x\r\nlast\r\n", apply("x\r\n", insert(2, "last")).content)
        assertEquals("x\r\nlast\r\n", apply("x\r\n", insert(3, "last")).content)
        assertEquals("\r\n", apply("x\r\n", range(1, 1, "")).content)
        assertEquals("x", apply("x\r\n", range(2, 2, "")).content)
        assertEquals("x\r\nnew", apply("x\r\n", range(2, 2, "new")).content)
        assertEquals("a\r\nb\rc\n", apply("a\r\nb\rc\n", range(2, 2, "b")).content)
        assertEquals("a\r\nB\nBB\rc\n", apply("a\r\nb\rc\n", range(2, 2, "B\nBB")).content)
        assertEquals("line_range_out_of_bounds", failure { apply("", range(1, 1, "a")) }.string("code"))
        assertEquals("insert_line_out_of_bounds", failure { apply("x\n", insert(4, "a")) }.string("code"))
        assertEquals("no_changes", failure { apply("x", insert(1, "")) }.string("code"))
        assertEquals("invalid_line_range", failure { apply("x\ny", range(2, 1, "")) }.string("code"))
    }

    @Test
    fun lineConflictsIdentifyBothOriginalEditsEvenAfterDeduplication() {
        val code = failure { apply("a\nb\nc", range(2, 3, "bc"), range(2, 3, "bc"), range(1, 2, "ab")) }
        assertEquals("overlapping_line_ranges", code.string("code"))
        assertEquals(JsonPrimitive(0), code["editIndex"])
        assertEquals(JsonPrimitive(2), code["conflictingEditIndex"])
        val inside = failure { apply("a\nb\nc", range(1, 2, "ab"), insert(2, "x")) }
        assertEquals("insert_inside_line_range", inside.string("code"))
        assertEquals(JsonPrimitive(0), inside["editIndex"])
        assertEquals(JsonPrimitive(1), inside["conflictingEditIndex"])
    }

    @Test
    fun originalSnapshotsMergeCompatibleAndIdenticalOverlapsInEitherOrder() {
        val source = "<section id=\"bag\">\r\n  <output>0</output>\r\n  <button>查看</button>"
        val a = quote("<section id=\"bag\">", "<section id=\"inventory\">")
        for (id in listOf("bag", "inventory")) {
            val b = quote(source, source.replace("bag", id).replace("查看", "打开背包"))
            for (edits in listOf(listOf(a, b), listOf(b, a), listOf(a, b, a))) {
                assertEquals(source.replace("bag", "inventory").replace("查看", "打开背包"), patchText(source, edits, path).content)
            }
        }
        for (edits in listOf(listOf(quote("A", "\"A\""), quote("B", "\"B\"")), listOf(quote("B", "\"B\""), quote("A", "\"A\"")))) {
            assertEquals("\"A\"\"B\"", patchText("AB", edits, path).content)
        }
        val small = quote("a", "a!")
        val wide = quote("a b", "a! b")
        val adjacent = quote(" b", "-b")
        assertEquals("a!! b", apply("a b", small, quote(" b", "! b")).content)
        for (edits in listOf(listOf(small, wide, adjacent), listOf(wide, adjacent, small))) {
            assertEquals("a!-b", patchText("a b", edits, path).content)
        }
        assertEquals("extra\nTAG\ntext", apply("tag\ntext", quote("tag", "TAG"), quote("tag\ntext", "extra\ntag\ntext")).content)
        val chinese = "<button>打开背包查看物品</button>"
        val left = quote("打开背包", "关闭背包")
        val right = quote(chinese, chinese.replace("物品", "道具"))
        assertEquals("<button>关闭背包查看道具</button>", apply(chinese, left, right).content)
        assertEquals("<button>关闭背包查看道具</button>", apply(chinese, right, left).content)
    }

    @Test
    fun incompatibleChangesNeverSynthesizeAHybridValue() {
        for ((old, left, right) in listOf(Triple("1", "21", "13"), Triple("1,000", "2,000", "1,500"),
            Triple("0.5", "1.5", "0.9"), Triple("v1.2.3", "v2.2.3", "v1.2.4"), Triple("-2.1e+10", "-3.1e+10", "-2.1e+11"))) {
            val source = "<output>$old</output>"
            for (alternative in listOf(quote(old, right), quote(source, "<output>$right</output>"))) {
                val first = quote(old, left)
                for (edits in listOf(listOf(first, alternative), listOf(alternative, first))) {
                    val issue = failure { patchText(source, edits, path) }
                    assertEquals("conflicting_patch_edits", issue.string("code"))
                    assertEquals(JsonPrimitive(1), issue["editIndex"])
                    assertEquals(JsonPrimitive(0), issue["conflictingEditIndex"])
                    assertFalse(issue.containsKey("fileIndex"))
                }
            }
        }
    }

    private fun apply(content: String, vararg edits: JsonObject): PatchedText = patchText(content, edits.toList(), path)
    private fun objectOf(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject
    private fun JsonObject.string(key: String): String = (getValue(key) as JsonPrimitive).content
    private fun failure(block: () -> Any?): JsonObject = try {
        block()
        throw AssertionError("Expected patch failure")
    } catch (error: PatchFailure) {
        assertTrue(error.issue.string("message").isNotBlank())
        error.issue
    }
    private fun quote(old: String, new: String): JsonObject = buildJsonObject { put("oldString", old); put("newString", new) }
    private fun insert(line: Int, new: String): JsonObject = buildJsonObject { put("insertAtLine", line); put("newString", new) }
    private fun range(start: Int, end: Int, new: String): JsonObject = buildJsonObject {
        put("startLine", start); put("endLine", end); put("newString", new)
    }
}
