package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.MarkdownSkillRepository
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.ToolNames
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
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
    private lateinit var db: DalappDatabase
    private lateinit var dao: MemoryDao
    private lateinit var root: File
    private lateinit var repo: MarkdownMemoryRepository
    private lateinit var tools: Map<String, AgentTool>

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, DalappDatabase::class.java).build()
        dao = db.memoryDao()
        root = temporary.newFolder("memory")
        repo = MarkdownMemoryRepository(root, dao)
        val local = LocalDirectoryWorkspace(temporary.newFolder("workspace"))
        tools = local.createTools(memory = repo.files).associateBy { it.definition.name }
    }

    @After
    fun tearDown() {
        preferenceScope.cancel()
        if (::db.isInitialized) db.close()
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

        val appRoot = temporary.newFolder("application")
        val store = PreferenceDataStoreFactory.create(scope = preferenceScope) { appRoot.resolve("test.preferences_pb") }
        val preferences = AppPreferencesStore(store, ProviderPreferences({ it }, { it }))
        val backupRepo = DalappRepository(db, repo, MarkdownSkillRepository(appRoot.resolve("skills")),
            preferences, AttachmentStore(appRoot.resolve("attachments")))

        assertEquals(
            mapOf("atlas/overview.md" to "publishedword", "atlas/places.MD" to "ridgeword"),
            backupRepo.snapshotForBackup(includeSecrets = false).memories,
        )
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
        val original = checkNotNull(dao.findByPath("note.md"))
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
        dao.upsert(MemoryDocEntity(path = path, title = title, body = original, updatedAt = 1L))

        val updates = dao.observeAll().produceIn(backgroundScope)
        try {
            val listed = updates.receive().single()
            assertEquals(title, listed.title)
            assertEquals(original, listed.body)
            assertEquals(listed, dao.searchFts("\"lastheadingword\"").single())
            assertEquals(listed, dao.searchLike("stbodywo").single())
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
        assertEquals("Room $path", body, dao.findByPath(path)?.body)
    }

    private suspend fun assertMissing(path: String) {
        assertNull("Markdown $path", repo.readMemory(path))
        assertNull("Room $path", dao.findByPath(path))
    }

    private suspend fun assertSearch(term: String, vararg paths: String) {
        // Query both DAO methods separately: the repository merges the two and could mask a broken FTS index.
        assertEquals("FTS $term", paths.toList(), dao.searchFts("\"$term\"").map { it.path })
        assertEquals("LIKE $term", paths.toList(), dao.searchLike(term).map { it.path })
    }
}
