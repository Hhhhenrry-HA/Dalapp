package com.henry.dalapp.env

import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class LookupTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun lookupSchemasReuseScopeAndDescribeTheActualInputShape() {
        val scope = buildJsonObject { put("type", "string") }
        val definitions = lookupDefinitions(scope).associateBy { it.name }
        assertEquals(setOf(ToolNames.LS, ToolNames.GLOB, ToolNames.GREP, ToolNames.READ), definitions.keys)
        definitions.values.forEach {
            assertTrue(it.readOnly)
            assertEquals(scope, it.parametersSchema.getValue("properties").jsonObject["scope"])
            assertFalse(it.parametersSchema.bool("additionalProperties"))
        }
        val read = definitions.getValue(ToolNames.READ).parametersSchema
        assertEquals(listOf(JsonPrimitive("path")), read.getValue("required").jsonArray)
        val fields = read.getValue("properties").jsonObject
        assertTrue(setOf("path", "tail", "offset", "column", "endColumn").all { it in fields })
        assertFalse("filePath" in fields)
    }

    @Test
    fun lsAndReadPaginateImmediateEntriesAndSuggestPaths() = runTest {
        val root = temp.newFolder("lookup")
        File(root, "notes").mkdir()
        File(root, "notes/nested.txt").writeText("nested")
        File(root, "one.md").writeText("one")
        val tools = LocalDirectoryWorkspace(root).createTools().associateBy { it.definition.name }
        val first = tools.getValue(ToolNames.LS).execute(args("path" to "", "limit" to 1))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, first.status)
        val page = Json.parseToJsonElement(first.contentJson).jsonObject
        assertEquals(listOf("notes"), page.paths())
        assertEquals(2, page.num("total"))
        val next = tools.getValue(ToolNames.READ).execute(args("path" to "", "offset" to page.num("nextOffset")))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, next.status)
        val rest = Json.parseToJsonElement(next.contentJson).jsonObject
        assertEquals(listOf("one.md"), rest.paths())
        assertEquals(JsonNull, rest["nextOffset"])
        val missing = tools.getValue(ToolNames.READ).execute(args("path" to "notes/nestd.txt"))
        val failure = Json.parseToJsonElement(missing.contentJson).jsonObject
        assertFalse(failure.bool("ok"))
        assertEquals("notes/nested.txt", failure.getValue("suggestions").jsonArray.first().jsonPrimitive.content)
    }

    @Test
    fun globMatchesZeroOrMoreDirectoriesAndRootRelativeOrScopedPatterns() = runTest {
        val fs = Files(
            files = listOf("src/A.md", "src/sub/b.TXT", "src/sub/skip.csv", "src/sub/1.md", "src2/z.md").associateWith { byteArrayOf() },
            dirs = setOf("src", "src/sub", "src2"),
        )
        val first = lookup(ToolNames.GLOB, args("path" to "src/", "pattern" to "**/[a-z].{md,txt}", "limit" to 1), fs)
        assertEquals(listOf("src/A.md"), first.paths())
        assertEquals(2, first.num("total"))
        assertTrue(first.bool("truncated"))
        val next = lookup(ToolNames.GLOB, args("path" to "src", "pattern" to "**/[a-z].{md,txt}", "offset" to first.num("nextOffset")), fs)
        assertEquals(listOf("src/sub/b.TXT"), next.paths())
        assertEquals(JsonNull, next["nextOffset"])
        val exact = lookup(ToolNames.GLOB, args("path" to "src/A.md", "pattern" to "a.md"), fs)
        assertEquals(listOf("src/A.md"), exact.paths())
        val absoluteToScopeRoot = lookup(ToolNames.GLOB, args("path" to "src", "pattern" to "src/*.[!b]d"), fs)
        assertEquals(listOf("src/A.md"), absoluteToScopeRoot.paths())
    }

    @Test
    fun invalidSelectorsDoNotBroadenTheSearch() = runTest {
        val root = temp.newFolder()
        root.resolve("secret.md").writeText("secret")
        val grep = LocalDirectoryWorkspace(root).createTools().single { it.definition.name == ToolNames.GREP }
        for (input in listOf("""{"pattern":"secret","path":null}""", """{"pattern":"secret","include":["*.md"]}""",
            """{"pattern":"secret","useRegex":"false"}""")) {
            val result = grep.execute(Json.parseToJsonElement(input).jsonObject)
            assertEquals(ToolOutcomeStatus.FAILED, result.status)
            assertFalse("items" in Json.parseToJsonElement(result.contentJson).jsonObject)
        }
    }

    @Test
    fun grepSearchesOnlyFilteredPathsAndPagesMatchingLinesOrFiles() = runTest {
        val fs = Files(
            files = mapOf(
                "notes/a.md" to "before\r\nDOT. one\rdot. two\nlast\n".encodeToByteArray(),
                "notes/b.md" to "dot. three\ndotx ignored".encodeToByteArray(),
                "notes/c.txt" to "dot. excluded".encodeToByteArray(),
                "outside.md" to "dot. elsewhere".encodeToByteArray(),
            ),
            dirs = setOf("notes"),
        )
        fun query(vararg rest: Pair<String, Any>) = args("path" to "notes", "pattern" to "dot.", "include" to "*.md", "useRegex" to false, *rest)
        val first = lookup(ToolNames.GREP, query("limit" to 2, "contextLines" to 1), fs)
        assertEquals(listOf(2, 3), first.items().map { it.num("line") })
        assertEquals("  1: before\n> 2: DOT. one\n  3: dot. two", first.items().first().str("context"))
        assertFalse(first.bool("searchComplete"))
        val rest = lookup(ToolNames.GREP, query("offset" to first.num("nextOffset")), fs)
        assertEquals(listOf("notes/b.md"), rest.paths())
        assertTrue(rest.bool("searchComplete"))
        assertEquals(3, rest.num("totalMatches"))
        val count = lookup(ToolNames.GREP, query("outputMode" to "count"), fs)
        assertEquals(listOf(2, 1), count.items().map { it.num("matchCount") })
        val matching = lookup(ToolNames.GREP, query("outputMode" to "files_with_matches", "offset" to 1), fs)
        assertEquals(listOf("notes/b.md"), matching.paths())
        assertEquals(setOf("notes/a.md", "notes/b.md"), fs.readPaths.toSet())
    }

    @Test
    fun skippedFilesAreNotMistakenForAnEmptyCompleteSearch() = runTest {
        val fs = Files(
            files = mapOf("binary" to byteArrayOf(0, 1), "invalid" to byteArrayOf(0xff.toByte()), "denied" to byteArrayOf(), "normal" to "ok".encodeToByteArray()),
            dirs = setOf("bad-dir"),
            blocked = setOf("link"),
            readFailure = setOf("denied"),
            listFailure = setOf("bad-dir"),
        )
        val listing = lookup(ToolNames.LS, args("path" to ""), fs)
        assertTrue(listing.items().single { it.str("path") == "link" }.bool("blocked"))
        val glob = lookup(ToolNames.GLOB, args("pattern" to "*"), fs)
        assertFalse(glob.bool("searchComplete"))
        assertEquals(setOf("bad-dir", "link"), glob.getValue("skippedPaths").jsonArray.map { it.jsonPrimitive.content }.toSet())
        val grep = lookup(ToolNames.GREP, args("pattern" to "not present"), fs)
        assertTrue(grep.bool("ok"))
        assertFalse(grep.bool("searchComplete"))
        assertEquals(0, grep.num("returned"))
        assertEquals(5, grep.num("skippedFiles"))
        val reasons = grep.getValue("readErrors").jsonArray.associate { it.jsonObject.str("path") to it.jsonObject.str("reason") }
        assertEquals("unsupported_text_file", reasons["binary"])
        assertEquals("unsupported_text_file", reasons["invalid"])
        assertEquals("list_failed", reasons["bad-dir"])
        assertEquals("read_failed", reasons["denied"])
        assertEquals("unsupported_path", reasons["link"])
        assertFalse("link" in fs.readPaths)
        assertEquals("unsupported_text_file", lookup(ToolNames.READ, args("path" to "binary"), fs).str("error"))
    }

    @Test
    fun readUsesPatchQuoteNumberingIncludingFinalEmptyLine() = runTest {
        val fs = Files(files = mapOf("text.md" to "a\r\nb\rc\n".encodeToByteArray(), "empty.md" to byteArrayOf()))
        val page = lookup(ToolNames.READ, args("path" to "text.md", "offset" to 2, "limit" to 1), fs)
        assertEquals(4, page.num("totalLines"))
        assertEquals("2\tb", page.str("content"))
        assertEquals(3, page.num("nextOffset"))
        val tail = lookup(ToolNames.READ, args("path" to "text.md", "tail" to 2), fs)
        assertEquals("3\tc\n4\t", tail.str("content"))
        assertEquals(JsonNull, tail["nextOffset"])
        assertEquals(0, lookup(ToolNames.READ, args("path" to "empty.md"), fs).num("totalLines"))
        assertEquals("read_offset_out_of_range", lookup(ToolNames.READ, args("path" to "text.md", "offset" to 5), fs).str("error"))
        assertEquals("read_tail_range_conflict", lookup(ToolNames.READ, args("path" to "text.md", "tail" to 1, "limit" to 1), fs).str("error"))
    }

    @Test
    fun readCanResumeASingleLongUnicodeLineFromEitherEnd() = runTest {
        val text = "a".repeat(LOOKUP_CHAR_BUDGET - 3) + "😺" + "z".repeat(10)
        val fs = Files(files = mapOf("wide.txt" to text.encodeToByteArray()))
        val head = lookup(ToolNames.READ, args("path" to "wide.txt"), fs)
        val forward = lookup(ToolNames.READ, args("path" to "wide.txt", "offset" to head.num("nextOffset"), "column" to head.num("nextColumn")), fs)
        assertTrue(head.str("content").length <= LOOKUP_CHAR_BUDGET)
        assertEquals(text, head.str("content").substringAfter('\t') + forward.str("content").substringAfter('\t'))
        assertEquals(JsonNull, forward["nextOffset"])
        val tail = lookup(ToolNames.READ, args("path" to "wide.txt", "tail" to 1), fs)
        val backward = lookup(ToolNames.READ, args("path" to "wide.txt", "offset" to tail.num("previousOffset"), "endColumn" to tail.num("previousEndColumn"), "limit" to 1), fs)
        assertTrue(tail.str("content").length <= LOOKUP_CHAR_BUDGET)
        assertEquals(text, backward.str("content").substringAfter('\t') + tail.str("content").substringAfter('\t'))
        assertEquals(JsonNull, backward["previousOffset"])
    }

    @Test
    fun projectFolderSearchesSkipGitAndIgnoredPathsButOtherWorkspacesDoNot() = runTest {
        val root = temp.newFolder("repo")
        fun write(path: String, text: String = "x") = File(root, path).apply { parentFile.mkdirs() }.writeText(text)
        write(".gitignore", "build/\n*.log\n!keep.log\n")
        write(".git/HEAD")
        write("build/out.txt")
        write("app/build/gen.txt")
        write("app/src/Main.kt")
        write("app/.gitignore", "/local.txt\n")
        write("app/local.txt")
        write("local.txt")
        write("debug.log")
        write("keep.log")
        val status = EnvironmentStatus("repo", "repo", EnvironmentKind.PROJECT_WORKSPACE, root.absolutePath, true)
        suspend fun glob(workspace: WorkspacePort, vararg fields: Pair<String, Any>): JsonObject {
            val tool = workspace.createTools().single { it.definition.name == ToolNames.GLOB }
            return Json.parseToJsonElement(tool.execute(args("pattern" to "**", *fields)).contentJson).jsonObject
        }

        val project = glob(LocalDirectoryWorkspace(root, status))
        assertEquals(listOf(".gitignore", "app/.gitignore", "app/src/Main.kt", "keep.log", "local.txt"), project.paths())
        assertTrue(project.bool("searchComplete"))
        // An explicitly chosen root is searched even when ignored; rules from above it still apply below it.
        assertEquals(listOf("build/out.txt"), glob(LocalDirectoryWorkspace(root, status), "path" to "build").paths())
        assertEquals(listOf("app/.gitignore", "app/src/Main.kt"), glob(LocalDirectoryWorkspace(root, status), "path" to "app").paths())
        // The assistant's own workspace keeps searching everything.
        assertEquals(10, glob(LocalDirectoryWorkspace(root)).num("total"))
    }

    @Test
    fun cancellationPropagatesInsteadOfBecomingASkippedFile() = runTest {
        val fs = object : FileAccess by Files(files = mapOf("cancelled.txt" to byteArrayOf())) {
            override suspend fun read(path: String, expectedSize: Long?): ByteArray = throw CancellationException("cancel lookup")
        }
        var cancelled = false
        try {
            lookup(ToolNames.GREP, args("pattern" to "text"), fs)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    private class Files(
        private val files: Map<String, ByteArray> = emptyMap(),
        dirs: Set<String> = emptySet(),
        blocked: Set<String> = emptySet(),
        private val readFailure: Set<String> = emptySet(),
        private val listFailure: Set<String> = emptySet(),
    ) : FileAccess {
        val readPaths = mutableListOf<String>()
        private val entries = (files.map { (path, data) -> FileEntry(path, false, data.size.toLong()) } +
            dirs.map { FileEntry(it, true, 0) } + blocked.map { FileEntry(it, true, 0, blocked = true) }).associateBy { it.path }
        override suspend fun stat(path: String): FileEntry? = entries[path]
        override suspend fun list(path: String): List<FileEntry> {
            if (path in listFailure) throw IOException("Cannot list $path")
            return entries.values.filter { it.path.substringBeforeLast('/', "") == path }
        }
        override suspend fun read(path: String, expectedSize: Long?): ByteArray {
            readPaths.add(path)
            if (path in readFailure) throw IOException("Cannot read $path")
            return files.getValue(path)
        }
    }

    private fun args(vararg fields: Pair<String, Any>) = buildJsonObject {
        fields.forEach { (key, value) ->
            put(key, when (value) {
                is Boolean -> JsonPrimitive(value)
                is Int -> JsonPrimitive(value)
                else -> JsonPrimitive(value.toString())
            })
        }
    }
    private fun JsonObject.items() = getValue("items").jsonArray.map { it.jsonObject }
    private fun JsonObject.paths() = items().map { it.str("path") }
    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.bool(key: String) = getValue(key).jsonPrimitive.boolean
    private fun JsonObject.num(key: String) = getValue(key).jsonPrimitive.int
}
