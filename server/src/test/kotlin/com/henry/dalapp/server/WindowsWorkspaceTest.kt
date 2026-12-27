package com.henry.dalapp.server

import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.*
import com.henry.dalapp.host.HostWorkspaceRequest
import com.henry.dalapp.host.WorkspaceAction
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

class WindowsWorkspaceTest {
    @get:Rule val temporary = TemporaryFolder()
    @Before fun requireWindows() = assumeTrue(windowsHost)

    private fun tools(root: Path, links: WorkspaceFileLinks = WindowsWorkspaceAccess) = assembleAssistantTools(
        ModelPreset(name = "fixture"), TurnWorkspaces(LocalDirectoryWorkspace(root.toFile(),
            EnvironmentStatus(LOCAL_WORKSPACE_ID, "server", EnvironmentKind.SERVER_WORKSPACE, root.toString(), true), links),
            LOCAL_WORKSPACE_ID, emptyList()),
        entry = AssistantEntry.Private,
    )

    @Test fun `one blocked entry does not hide the report or prevent revision and delivery`() = runTest {
        val root = temporary.newFolder().toPath().toRealPath()
        val original = Files.writeString(root.resolve("report.txt"), "before")
        val linked = Files.writeString(root.resolve("linked"), "unrelated")
        Files.createLink(root.resolve("another"), linked)
        val registry = tools(root)
        suspend fun call(name: String, path: String, text: String? = null) = checkNotNull(registry.find(name)).execute(buildJsonObject {
            put("path", path)
            if (text != null) put("content", text)
        })
        val list = call(ToolNames.LS, "")
        assertEquals(ToolOutcomeStatus.SUCCEEDED, list.status)
        val items = Json.parseToJsonElement(list.contentJson).jsonObject.getValue("items").jsonArray.map { it.jsonObject }
        assertEquals(setOf("report.txt", "linked", "another"), items.map { it.getValue("path").jsonPrimitive.content }.toSet())
        assertEquals(2, items.count { it["blocked"] == JsonPrimitive(true) })
        assertEquals(ToolOutcomeStatus.FAILED, call(ToolNames.READ, "linked").status)
        val edit = call(ToolNames.WRITE, "report.txt", "after")
        assertEquals(edit.contentJson, ToolOutcomeStatus.SUCCEEDED, edit.status)
        assertEquals("after", Files.readString(original))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, call(ToolNames.PRESENT, "report.txt").status)
        assertEquals("unrelated", Files.readString(linked))
    }

    @Test fun `batch publication checks the actual target parent after preparation`() = runTest {
        val root = temporary.newFolder().toPath().toRealPath()
        val destination = Files.createDirectory(root.resolve("reports"))
        var publishing = false
        var swapped = false
        val links = object : WorkspaceFileLinks by WindowsWorkspaceAccess {
            override fun <T> withDirectory(path: Path, use: () -> T): T {
                if (publishing && path == destination && !swapped) {
                    swapped = true
                    Files.move(destination, root.resolve("previous"))
                    Files.createDirectory(destination)
                    Files.writeString(destination.resolve("external"), "unchanged")
                }
                val previous = publishing
                publishing = path.fileName.toString().startsWith(com.henry.dalapp.model.WorkspacePath.STAGING_PREFIX)
                return try { WindowsWorkspaceAccess.withDirectory(path, use) } finally { publishing = previous }
            }
        }
        val edit = checkNotNull(tools(root, links).find(ToolNames.WRITE)).execute(buildJsonObject {
            put("path", "reports/report.txt"); put("content", "weekly")
        })
        assertTrue(swapped)
        assertEquals(ToolOutcomeStatus.FAILED, edit.status)
        assertFalse(Files.exists(destination.resolve("report.txt")))
        assertEquals("unchanged", Files.readString(destination.resolve("external")))
    }

    @Test fun `creating a workspace below a junction has no external side effects`() {
        val root = temporary.newFolder().toPath()
        val outside = temporary.newFolder().toPath()
        val alias = root.resolve("alias")
        withDirectoryAlias(alias, outside) {
            assertThrows(IOException::class.java) { tools(alias.resolve("new")) }
            assertFalse(Files.exists(outside.resolve("new")))
        }
    }

    @Test fun `final browser operation cannot consume a replacement at the same path`() {
        for (action in listOf(WorkspaceAction.DELETE, WorkspaceAction.MOVE, WorkspaceAction.SAVE, WorkspaceAction.IMPORT)) {
            val root = temporary.newFolder().toPath().toRealPath()
            val private = temporary.newFolder().toPath().toRealPath()
            val journal = WorkspaceMoveJournal(private.resolve("move.json"))
            val importing = action == WorkspaceAction.IMPORT
            val file = if (importing) private.resolve("upload.part") else Files.writeString(root.resolve("report"), "original")
            val swap = Files.writeString(private.resolve("swap"), "external")
            val before = if (importing) "" else revision(WindowsPaths.attributes(file))
            val access = object : WorkspaceAccess by WindowsWorkspaceAccess {
                override fun <T> atDirectory(root: Path, parts: List<String>, block: (WorkspaceAccess.Directory) -> T): T =
                    WindowsWorkspaceAccess.atDirectory(root, parts) { dir ->
                        block(object : WorkspaceAccess.Directory by dir {
                            fun switchFiles() {
                                Files.move(file, private.resolve("saved"))
                                Files.move(swap, file)
                            }
                            override fun deleteFile(leaf: Path, expected: BasicFileAttributes?) {
                                if (leaf.toString() == "report") switchFiles()
                                dir.deleteFile(leaf, expected)
                            }
                            override fun moveExclusive(leaf: Path, target: WorkspaceAccess.Directory, targetLeaf: Path, expected: BasicFileAttributes) {
                                switchFiles()
                                dir.moveExclusive(leaf, target, targetLeaf, expected)
                            }
                            override fun replaceFile(staging: Path, leaf: Path, expected: BasicFileAttributes, stagedKey: Any,
                                                     edit: HostWorkspaceRequest, journal: WorkspaceMoveJournal) {
                                switchFiles()
                                dir.replaceFile(staging, leaf, expected, stagedKey, edit, journal)
                            }
                            override fun publish(leaf: Path, source: Path, sourceKey: Any, digest: String?) {
                                switchFiles()
                                dir.publish(leaf, source, sourceKey, digest)
                            }
                        })
                    }
            }
            val request = HostWorkspaceRequest(action, if (importing) "" else "report", target = "published",
                original = "original", text = "edited", revision = before)
            val reply = ServerWorkspace(root, journal, access).execute(request, staging = if (importing) file else null)
            assertEquals(action.name, "WORKSPACE_CHANGED", reply.error)
            assertEquals("external", Files.readString(file))
            assertFalse(Files.exists(root.resolve("published")))
            assertNull(journal.read())
        }
    }
}
