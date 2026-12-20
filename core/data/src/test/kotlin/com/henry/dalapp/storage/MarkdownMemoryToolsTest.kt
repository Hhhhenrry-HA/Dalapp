package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentRunEvent
import com.henry.dalapp.agent.AgentRunner
import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ApprovalRequester
import com.henry.dalapp.agent.DalappPrompts
import com.henry.dalapp.agent.HistoryProjector
import com.henry.dalapp.agent.MemoryDescription
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.LlmAdapter
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.LlmChatResult
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.StreamDraft
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolRegistry
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.ToolNames
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MarkdownMemoryToolsTest {
    @get:Rule val temporary = TemporaryFolder()

    private val preferenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var db: LocalDatabases
    private lateinit var dao: MemoryDao
    private lateinit var root: File
    private lateinit var repo: MarkdownMemoryRepository
    private lateinit var tools: Map<String, AgentTool>

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = memoryDatabases(context)
        dao = db.main.memoryDao()
        val homes = temporary.newFolder("assistants")
        repo = AssistantDirectories(homes, dao).forAssistant(java.util.UUID.randomUUID().toString())
        root = homes.resolve(repo.scope).resolve("memory")
        val local = LocalDirectoryWorkspace(temporary.newFolder("workspace"))
        tools = local.createTools(memory = repo.files).associateBy { it.definition.name }
    }

    @After
    fun tearDown() {
        preferenceScope.cancel()
        if (::db.isInitialized) db.close()
    }

    @Test
    fun memoryToolHistoryKeepsTheOldReadWhenTheNextReadSeesAnEdit() = runTest {
        val path = "note.md"
        val oldBody = "# Original memory"
        val newBody = "# Revised memory"
        val readArgs = buildJsonObject { put("scope", "memory"); put("path", path) }
        val chat = applicationRepository()
        val owner = chat.ensureAssistant()
        val memory = chat.memoryFor(owner)
        assertTrue(memory.saveIfCurrent(path, oldBody, null))
        val firstRead = ToolCall("read-before-edit", ToolNames.READ, readArgs.toString(), providerId = "provider-read-1")
        val nextRead = ToolCall("read-after-edit", ToolNames.READ, readArgs.toString())
        val replies = listOf(firstRead, null, nextRead, null).iterator()
        val requests = mutableListOf<LlmChatRequest>()
        val runner = AgentRunner(object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                requests += request
                val call = replies.next()
                return LlmChatResult(
                    text = if (call == null) "done" else "",
                    toolCalls = listOfNotNull(call),
                    requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"),
                )
            }

            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
        })
        val preset = ModelPreset(name = "Test", model = "mock")
        val local = LocalDirectoryWorkspace(temporary.newFolder("turn-workspace"))
        val approval = object : ApprovalRequester {
            override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean = error("Unexpected approval")
        }
        suspend fun runTurn(question: AgentMessage): String {
            val id = chat.saveQuestion(owner, question, preset.id)
            runner.run(
                preset, DalappPrompts.buildSystemPrompt(directory = memory.directory()),
                HistoryProjector.projectForModel(chat.getMessages(id), preset),
                ToolRegistry(local.createTools(memory = memory.files)), ApprovalMode.AUTO, approval, id,
                onEvent = { event ->
                    when (event) {
                        is AgentRunEvent.AssistantCommitted -> chat.commitReply(id, event.message)
                        is AgentRunEvent.ToolFinished -> assertTrue(chat.appendMessage(id, event.message))
                        else -> Unit
                    }
                },
            )
            chat.completeRun(id)
            return id
        }
        fun receipts(messages: List<AgentMessage>, vararg calls: ToolCall): List<JsonObject> {
            val exchanges = messages.filter { it.role == MessageRole.TOOL || it.toolCalls.isNotEmpty() }
            assertEquals(calls.size * 2, exchanges.size)
            return calls.mapIndexed { index, call ->
                val request = exchanges[index * 2]
                val result = exchanges[index * 2 + 1]
                assertEquals(MessageRole.ASSISTANT, request.role)
                assertEquals(call, request.toolCalls.single())
                assertEquals(MessageRole.TOOL, result.role)
                assertEquals(call.providerId ?: call.id, result.toolCallId)
                assertEquals(call.name, result.toolName)
                assertEquals(ToolOutcomeStatus.SUCCEEDED, result.toolStatus)
                Json.parseToJsonElement(result.content).jsonObject.also {
                    assertEquals(JsonPrimitive(true), it["ok"])
                    assertEquals(JsonPrimitive("memory"), it["scope"])
                    assertEquals(JsonPrimitive(path), it["path"])
                }
            }
        }
        fun readBody(receipt: JsonObject) = receipt.getValue("content").jsonPrimitive.content.substringAfter('\t')

        val firstQuestion = AgentMessage(role = MessageRole.USER, content = "turn-1")
        val id = runTurn(firstQuestion)
        assertEquals(listOf(firstQuestion), requests.first().messages)
        val originalRead = receipts(chat.getMessages(id), firstRead).single()
        assertEquals(oldBody, readBody(originalRead))

        assertTrue(memory.saveIfCurrent(path, newBody, oldBody))
        runTurn(AgentMessage(role = MessageRole.USER, content = "turn-2"))

        assertEquals(4, requests.size)
        assertTrue(requests.all { it.systemPrompt == requests.first().systemPrompt })
        assertTrue(requests.all { oldBody !in it.systemPrompt && newBody !in it.systemPrompt })
        assertTrue(requests.first().systemPrompt.contains(path))
        val (replayedRead, updatedRead) = receipts(requests.last().messages, firstRead, nextRead)
        assertEquals(originalRead, replayedRead)
        assertEquals(newBody, readBody(updatedRead))
        assertEquals(listOf(originalRead, updatedRead), receipts(chat.getMessages(id), firstRead, nextRead))
    }

    @Test
    fun firstWriteAndPatchPublishQueryableMarkdownFromAnEmptyMemoryRoot() = runTest {
        val description = "团队规划"
        val text = MemoryDescription.compose(description, "测试记忆内容。\n", "")
        for ((tool, path) in listOf(ToolNames.WRITE to "团队规划.md", ToolNames.APPLY_PATCH to "team.md")) {
            assertEquals(JsonPrimitive(0), call(ToolNames.LS, """{"path":""}""")["total"])
            val file = buildJsonObject { put("path", path); put("content", text) }
            val args = if (tool == ToolNames.WRITE) file else buildJsonObject { put("files", JsonArray(listOf(file))) }
            call(tool, args.toString())
            // Check the physical directory too: ls deliberately hides staging entries.
            assertEquals(listOf(path), root.list()!!.toList())
            val listed = call(ToolNames.LS, """{"path":""}""").getValue("items") as JsonArray
            assertEquals(JsonPrimitive(path), listed.single().jsonObject["path"])
            val read = call(ToolNames.READ, """{"path":"$path"}""")
            assertEquals(text, read.getValue("content").jsonPrimitive.content.lines().joinToString("\n") { it.substringAfter('\t') })
            assertDocument(path, text)
            val entry = Json.parseToJsonElement(repo.directory().listing).jsonObject
            assertEquals(JsonPrimitive(path), entry["path"])
            assertEquals(JsonPrimitive(description), entry["description"])
            call(ToolNames.DELETE, """{"path":"$path"}""")
            assertMissing(path)
            assertTrue(root.list()!!.isEmpty())
        }
    }

    @Test
    fun onlyPathsAndOptedInDescriptionsEnterTheDirectory() = runTest {
        val profile = ResidentProfile(name = "assistant-name-781", identity = "role-125", soul = "voice-365", user = "user-812")
        val old = MemoryDescription.compose("travel-intro-74", "# heading-683\nbody-942", "")
        write("user.md", "private-784")
        write("trips/note.md", old)
        write("SOUL.md", "private-782")
        root.resolve(".dalapp-txn-abandoned/old.md").apply { parentFile!!.mkdirs(); writeText("secret") }
        val initial = repo.directory()
        val entries = initial.listing.lines().map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(listOf("SOUL.md", "trips/note.md", "user.md"), entries.map { it.getValue("path").jsonPrimitive.content })
        assertEquals(listOf(JsonPrimitive("travel-intro-74")), entries.mapNotNull { it["description"] })
        val before = DalappPrompts.buildSystemPrompt(profile, initial)
        for (prompt in listOf(before, DalappPrompts.buildSystemPrompt(profile, initial, supportsTools = false))) {
            for (field in listOf(profile.name, profile.identity, profile.soul, profile.user, "travel-intro-74")) assertTrue(field in prompt)
            for (privateText in listOf("heading-683", "body-942", "private-784", "private-782")) assertFalse(privateText in prompt)
        }

        call(ToolNames.GREP, """{"pattern":"body-942"}""")
        call(ToolNames.READ, """{"path":"trips/note.md"}""")
        call(ToolNames.APPLY_PATCH, """{"files":[{"path":"trips/note.md","edits":[{"oldString":"heading-683","newString":"renamed-795"}]}]}""")
        val edited = old.replace("heading-683", "renamed-795")
        val appended = edited + "\nnew-detail-801"
        assertTrue(repo.saveIfCurrent("trips/note.md", appended, edited))
        write("user.md", "latest-user-note-381")
        assertTrue(before.encodeToByteArray().contentEquals(DalappPrompts.buildSystemPrompt(profile, repo.directory()).encodeToByteArray()))

        val updated = MemoryDescription.compose("different-intro-942", MemoryDescription.body(appended), appended)
        assertTrue(repo.saveIfCurrent("trips/note.md", updated, appended))
        val changed = DalappPrompts.buildSystemPrompt(profile, repo.directory())
        assertEquals(before.replace("travel-intro-74", "different-intro-942"), changed)
        assertEquals(updated, repo.snapshot()["trips/note.md"])
        // Use a fresh tool run after the manual edit; the old one observed the previous revision.
        val next = LocalDirectoryWorkspace(temporary.newFolder("next")).createTools(memory = repo.files)
        tools = next.associateBy { it.definition.name }
        val beforeRewrite = repo.directory().listing
        write("trips/note.md", "replacement-935")
        assertEquals(beforeRewrite, repo.directory().listing)
        assertDocument("trips/note.md", MemoryDescription.compose("different-intro-942", "replacement-935", updated))
        call(ToolNames.MOVE, """{"fromPath":"trips/note.md","toPath":"new.md"}""")
        val moved = repo.directory().listing
        assertTrue("new.md" in moved && "different-intro-942" in moved && "trips/note.md" !in moved)
        call(ToolNames.DELETE, """{"path":"new.md"}""")
        assertFalse("different-intro-942" in repo.directory().listing)
    }

    @Test
    fun batchSplitAndMoveReplaceTheOriginalInBothIndexes() = runTest {
        write("atlas.md", "# Atlas\nretiredword")
        assertSearch("retiredword", "atlas.md")

        val failed = call(
            ToolNames.APPLY_PATCH,
            """{"files":[
                {"path":"atlas.md","delete":true},
                {"path":"atlas/places.md","content":"ridgeword"},
                {"path":"atlas/missing.md","delete":true}
            ]}""",
            ToolOutcomeStatus.FAILED,
        )
        assertEquals(JsonPrimitive("failed"), failed["phase"])
        assertDocument("atlas.md", "# Atlas\nretiredword")
        assertMissing("atlas/places.md")
        assertSearch("retiredword", "atlas.md")
        assertSearch("ridgeword")

        call(
            ToolNames.APPLY_PATCH,
            """{"files":[
                {"path":"atlas.md","moveTo":"atlas/overview.md","edits":[{"oldString":"retiredword","newString":"currentword"}]},
                {"path":"atlas/places.md","content":"# Places\nridgeword"}
            ]}""",
        )
        assertMissing("atlas.md")
        assertDocument("atlas/overview.md", "# Atlas\ncurrentword")
        assertDocument("atlas/places.md", "# Places\nridgeword")
        assertSearch("retiredword")
        assertSearch("currentword", "atlas/overview.md")
        assertSearch("ridgeword", "atlas/places.md")
    }

    @Test
    fun directoryOverwriteAndRecursiveDeleteRemoveEverySupersededDocument() = runTest {
        write("incoming/common.md", "replacementword")
        write("incoming/sections/new.md", "sectionword")
        write("published/common.md", "discardedword")
        write("published/obsolete/old.md", "obsoleteword")
        assertSearch("replacementword", "incoming/common.md")
        assertSearch("sectionword", "incoming/sections/new.md")
        assertSearch("discardedword", "published/common.md")
        assertSearch("obsoleteword", "published/obsolete/old.md")

        call(ToolNames.MOVE, """{"fromPath":"incoming","toPath":"published","overwrite":true}""")
        assertMissing("incoming/common.md")
        assertMissing("incoming/sections/new.md")
        assertMissing("published/obsolete/old.md")
        assertDocument("published/common.md", "replacementword")
        assertDocument("published/sections/new.md", "sectionword")
        assertSearch("discardedword")
        assertSearch("obsoleteword")
        assertSearch("replacementword", "published/common.md")
        assertSearch("sectionword", "published/sections/new.md")

        call(ToolNames.DELETE, """{"path":"published"}""")
        assertFalse(root.resolve("published").exists())
        assertMissing("published/common.md")
        assertMissing("published/sections/new.md")
        assertSearch("replacementword")
        assertSearch("sectionword")
    }

    @Test
    fun backupSnapshotContainsOnlyPublishedMarkdown() = runTest {
        write("atlas/overview.md", "publishedword")
        write("atlas/places.MD", "ridgeword")
        // These are files on disk, not tool writes. A snapshot must exclude both
        // abandoned staging trees and Markdown-shaped staging files.
        root.resolve(".dalapp-txn-abandoned/old.md").apply { parentFile!!.mkdirs(); writeText("hidden") }
        root.resolve("atlas/.dalapp-txn-preview.md").writeText("hidden")
        root.resolve("atlas/notes.txt").writeText("hidden")

        assertEquals(
            mapOf("atlas/overview.md" to "publishedword", "atlas/places.MD" to "ridgeword"),
            repo.snapshot(),
        )
    }

    private fun applicationRepository(): DalappRepository {
        val appRoot = temporary.newFolder("application")
        val store = PreferenceDataStoreFactory.create(scope = preferenceScope) { appRoot.resolve("test.preferences_pb") }
        val preferences = AppPreferencesStore(store, ProviderPreferences({ it }, { it }))
        return DalappRepository(db, AssistantDirectories(appRoot.resolve("assistants"), dao), appRoot.resolve("skills"),
            preferences, AttachmentStore(appRoot.resolve("attachments")))
    }

    @Test
    fun editorAndRestoreUseTheExactPathChosenByTheTool() = runTest {
        write("note.md", "original")
        write(" note.md", "original")
        assertEquals(true, repo.saveIfCurrent(" note.md", "changed", "original"))
        assertDocument("note.md", "original")
        assertDocument(" note.md", "changed")
        assertEquals(" note.md", repo.prepareRestore(" note.md", "incoming").second.path)
        assertEquals(mapOf("note.md" to "original", " note.md" to "changed"), repo.snapshot())
    }

    @Test
    fun staleEditorSaveCannotOverwriteTheToolWriteOrItsIndex() = runTest {
        write("note.md", "editororiginal")
        assertSearch("editororiginal", "note.md")
        val original = checkNotNull(dao.findByPath("note.md", repo.scope))
        write("note.md", "latestword")

        assertFalse(repo.saveIfCurrent("note.md", "staledraft", original.body))
        assertFalse(repo.saveIfCurrent("note.md", "newdraft", null))
        assertFalse(repo.deleteIfCurrent(original))
        assertDocument("note.md", "latestword")
        assertSearch("editororiginal")
        assertSearch("staledraft")
        assertSearch("latestword", "note.md")
    }

    @Test
    fun oversizedHistoricalMemoryCanBeListedSearchedAndReeditedWithoutLosingItsTail() = runTest {
        val path = "large.md"
        // The heading alone exceeds Android's default CursorWindow; UTF-8 characters cross byte chunk boundaries.
        val title = "x界🛰 ".repeat(250_000) + "lastheadingword"
        val original = "# $title\n\nbody before lastbodyword"
        root.resolve(path).writeText(original)
        dao.upsert(MemoryDocEntity(path = path, title = title, body = original, updatedAt = 1L, scope = repo.scope))

        val updates = dao.observeAll(repo.scope).produceIn(backgroundScope)
        try {
            val listed = updates.receive().single()
            assertEquals(title, listed.title)
            assertEquals(original, listed.body)
            assertEquals(listed, dao.searchFts("\"lastheadingword\"", repo.scope).single())
            assertEquals(listed, dao.searchLike("stbodywo", repo.scope).single())
            assertEquals(listOf(listed), repo.search("lastbodyword"))

            val edited = original.replace("lastbodyword", "newbodyword")
            assertTrue(repo.saveIfCurrent(path, edited, listed.body))
            val current = updates.receive().single()
            assertEquals(listed.rowid, current.rowid)
            assertEquals(title, current.title)
            assertEquals(edited, current.body)
            assertEquals(edited, repo.readMemory(path))
            assertSearch("lastbodyword")
            assertSearch("newbodyword", path)
            assertFalse(repo.deleteIfCurrent(listed))
            assertTrue(repo.deleteIfCurrent(current))
        } finally {
            updates.cancel()
        }
    }

    private suspend fun write(path: String, content: String) {
        call(ToolNames.WRITE, buildJsonObject { put("path", path); put("content", content) }.toString())
    }

    private suspend fun call(
        name: String,
        payload: String,
        expected: ToolOutcomeStatus = ToolOutcomeStatus.SUCCEEDED,
    ): JsonObject {
        val args = Json.parseToJsonElement(payload).jsonObject
        val result = tools.getValue(name).execute(JsonObject(args + ("scope" to JsonPrimitive("memory"))))
        assertEquals("$name: ${result.contentJson}", expected, result.status)
        return Json.parseToJsonElement(result.contentJson).jsonObject
    }

    private suspend fun assertDocument(path: String, body: String) {
        assertEquals("Markdown $path", body, repo.readMemory(path))
        assertEquals("Room $path", body, dao.findByPath(path, repo.scope)?.body)
    }

    private suspend fun assertMissing(path: String) {
        assertNull("Markdown $path", repo.readMemory(path))
        assertNull("Room $path", dao.findByPath(path, repo.scope))
    }

    private suspend fun assertSearch(term: String, vararg paths: String) {
        // Query both DAO methods separately: the repository merges the two and could mask a broken FTS index.
        assertEquals("FTS $term", paths.toList(), dao.searchFts("\"$term\"", repo.scope).map { it.path })
        assertEquals("LIKE $term", paths.toList(), dao.searchLike(term, repo.scope).map { it.path })
    }
}
