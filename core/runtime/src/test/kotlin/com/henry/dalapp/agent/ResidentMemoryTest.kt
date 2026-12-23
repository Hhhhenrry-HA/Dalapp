package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResidentMemoryTest {
    @Test fun catalogHasDeterministicEscapedWholeEntriesAndCountsOmissions() {
        val first = "a/line\nbreak\".md"
        val paths = listOf(first) + (1..400).map { "things/$it.md" }
        val catalog = MemoryDirectory.from(paths.reversed())
        assertEquals(catalog.listing, MemoryDirectory.from(paths).listing)
        val shown = catalog.listing.lines().map { Json.parseToJsonElement(it).jsonObject.getValue("path").jsonPrimitive.content }
        assertEquals(first, shown.first())
        assertEquals(paths.sorted().take(shown.size), shown)
        assertTrue(catalog.omitted > 0)
        assertEquals(paths.size, shown.size + catalog.omitted)
        assertFalse(MemoryDirectory.from(listOf("x".repeat(3000) + ".md")).isEmpty)
    }

    @Test fun directoryDescriptionsAreExplicitAndIndependentOfMarkdownHeadings() {
        val detail = "# book-list\nprivate-line\n"
        val description = "书单📝"
        val marked = MemoryDescription.compose(description, detail, "")
        val crlf = marked.replace("\n", "\r\n")
        assertNull(MemoryDescription.parse(detail))
        assertNull(MemoryDescription.parse("# me\n$marked"))
        assertNull(MemoryDescription.parse(marked.replace("-->", "--> inline")))
        assertNull(MemoryDescription.parse(marked.replace(description, "x".repeat(MemoryDescription.MAX_LENGTH + 1))))
        assertEquals(description, MemoryDescription.parse(crlf))
        val headerOnly = marked.substringBefore('\n')
        assertEquals(marked, MemoryDescription.compose(description, detail, headerOnly))
        assertEquals(crlf, MemoryDescription.compose(description, MemoryDescription.body(crlf), crlf))
        assertEquals(detail, MemoryDescription.compose("", MemoryDescription.body(marked), marked))
    }

    @Test fun profileProposalsRequireApprovalAndNeverAdoptAnUnseenChange() = runTest {
        val initial = ResidentProfile("A", "helper", "style", "shared")
        var stored = initial
        val tool = UpdateProfileTool(initial) { before, after ->
            (before == stored).also { if (it) stored = after }
        }
        for (mode in ApprovalMode.entries) assertTrue(tool.requiresApproval(mode))
        val invalid = buildJsonObject { put("name", "B"); put("user", false) }
        assertEquals(ToolOutcomeStatus.FAILED, tool.prepare(invalid).failure?.status)
        val rename = tool.prepare(buildJsonObject { put("name", "B") })
        assertEquals(buildJsonObject {
            put(UpdateProfileTool.BEFORE, buildJsonObject { put("name", "A") })
            put("name", "B")
        }, rename.preview)
        val unshared = UpdateProfileTool(initial, canEditUser = false) { _, _ -> error("not authorized") }
        assertFalse(UpdateProfileTool.USER in unshared.definition.parametersSchema.getValue("properties").jsonObject)
        assertEquals(ToolOutcomeStatus.FAILED, unshared.prepare(buildJsonObject { put("user", "new") }).failure?.status)
        assertEquals(initial, stored)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, rename.invoke().status)
        assertEquals(initial.copy(name = "B"), stored)
        val clearUser = tool.prepare(buildJsonObject { put("user", "") })
        assertEquals(ToolOutcomeStatus.SUCCEEDED, clearUser.invoke().status)
        assertEquals(initial.copy(name = "B", user = ""), stored)
        val pending = tool.prepare(buildJsonObject { put("identity", "new role"); put("soul", "new style") })
        val external = stored.copy(soul = "external")
        stored = external
        assertEquals(ToolOutcomeStatus.FAILED, pending.invoke().status)
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(buildJsonObject { put("name", "C") }).status)
        assertEquals(external, stored)
    }
}
