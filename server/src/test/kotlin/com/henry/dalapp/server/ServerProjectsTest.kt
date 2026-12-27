package com.henry.dalapp.server

import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.InteractiveTerminalSession
import com.henry.dalapp.env.PROJECT_CHUNK_BYTES
import com.henry.dalapp.env.PreparedCommand
import com.henry.dalapp.env.ProjectChannel
import com.henry.dalapp.env.ProjectRejected
import com.henry.dalapp.env.RemoteProjectWorkspace
import com.henry.dalapp.env.ShellExecResult
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostProject
import com.henry.dalapp.host.HostProjectActions
import com.henry.dalapp.host.HostRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class ServerProjectsTest {
    @get:Rule val folder = TemporaryFolder()

    private val opened = mutableListOf<Path>()
    private val openedTools = mutableListOf<List<Path>>()
    private val commands = serverPlatform.commands.withShell { root, toolDirs ->
        opened.add(root)
        openedTools.add(toolDirs)
        object : ShellExecutionPort {
            override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) =
                PreparedCommand(".") { ShellExecResult(0, "", "") }
            override suspend fun openInteractiveTerminal(cols: Int, rows: Int): InteractiveTerminalSession = error("Unexpected terminal")
        }
    }

    private fun ServerProjects.send(action: String, project: HostProject? = null) = request(HostRequest(action, project = project))

    @Test fun `a registered folder is reachable only by granted assistants and survives removal`() = runBlocking {
        val root = folder.newFolder().toPath()
        ServerStore(root).use { store ->
            val a = HostAssistant(UUID.randomUUID().toString(), "A", "model").also { assertTrue(store.create(it)) }
            val b = HostAssistant(UUID.randomUUID().toString(), "B", "model").also { assertTrue(store.create(it)) }
            val repo = folder.newFolder("repo").toPath().toRealPath()
            Files.writeString(repo.resolve("README.md"), "kept")
            val projects = ServerProjects(store, this, commands)

            val added = projects.send(HostProjectActions.SAVE, HostProject(name = "", path = repo.toString(), assistants = listOf(a.id)))
            assertTrue(added.error, added.ok)
            val project = added.projects!!.single()
            assertEquals(repo.toString(), project.path)
            assertEquals(listOf(a.id), project.assistants)
            assertEquals(HostProjectActions.DUPLICATE,
                projects.send(HostProjectActions.SAVE, HostProject(name = "x", path = repo.toString())).error)
            assertEquals(HostProjectActions.RESERVED,
                projects.send(HostProjectActions.SAVE, HostProject(name = "x", path = root.toRealPath().toString())).error)
            assertEquals(HostProjectActions.MISSING,
                projects.send(HostProjectActions.SAVE, HostProject(name = "x", path = repo.resolve("absent").toString())).error)

            assertTrue(projects.targets(b.id).isEmpty())
            val target = projects.targets(a.id).single()
            assertEquals(EnvironmentKind.PROJECT_WORKSPACE, target.kind)
            assertTrue(opened.isEmpty())
            val endpoint = checkNotNull(target.open())
            assertEquals(listOf(repo), opened)
            assertEquals("kept", endpoint.workspace.files.readDocument("README.md"))

            // An edit based on an old revision is rejected rather than overwriting the newer list.
            val moved = projects.send(HostProjectActions.SAVE, project.copy(assistants = listOf(b.id))).projects!!.single()
            assertEquals("STALE", projects.send(HostProjectActions.SAVE, project.copy(assistants = listOf(a.id, b.id))).error)
            assertFalse(target.current())
            assertTrue(projects.targets(b.id).single().current())

            // Retiring an assistant ends its grant; removing the record leaves the folder intact.
            store.retire(b.id)
            assertTrue(projects.targets(b.id).isEmpty())
            val current = store.project(moved.id)!!
            assertTrue(current.assistants.isEmpty())
            assertTrue(projects.send(HostProjectActions.REMOVE, current).projects!!.isEmpty())
            assertEquals("kept", Files.readString(repo.resolve("README.md")))
        }
    }

    @Test fun `a granted phone assistant edits and runs commands in the folder until revoked`() = runBlocking {
        val root = folder.newFolder().toPath()
        ServerStore(root).use { store ->
            val repo = folder.newFolder("repo").toPath().toRealPath()
            Files.writeString(repo.resolve("README.md"), "kept")
            val projects = ServerProjects(store, this, commands)
            val phone = UUID.randomUUID().toString()
            val project = projects.send(HostProjectActions.SAVE,
                HostProject(name = "repo", path = repo.toString(), phoneAssistants = listOf(phone))).projects!!.single()
            assertEquals(listOf(phone), project.phoneAssistants)

            fun channel(assistant: String) = ProjectChannel { call ->
                val reply = projects.call(HostRequest(HostProjectActions.CALL, assistantId = assistant, projectCall = call))
                if (!reply.ok) throw ProjectRejected(reply.error)
                checkNotNull(reply.projectResult)
            }
            val status = EnvironmentStatus(project.id, project.name, EnvironmentKind.PROJECT_WORKSPACE, project.path, true)
            val remote = RemoteProjectWorkspace(status, channel(phone))

            // The caller's transaction runs over host primitives and lands in the real folder.
            assertEquals("kept", remote.files.readDocument("README.md"))
            val large = "x".repeat(PROJECT_CHUNK_BYTES + 17)
            assertTrue(remote.files.editDocument("notes/big.txt", large) { it == null })
            assertEquals(large, Files.readString(repo.resolve("notes/big.txt")))
            assertEquals(large, remote.files.readDocument("notes/big.txt"))
            assertEquals(0, remote.prepareCommand("true").execute().exitCode)

            // Another phone assistant has no grant, and revocation applies to the next call.
            val stranger = RemoteProjectWorkspace(status, channel(UUID.randomUUID().toString()))
            assertEquals("FORBIDDEN", assertThrows(ProjectRejected::class.java) {
                runBlocking { stranger.files.readDocument("README.md") }
            }.code)
            projects.send(HostProjectActions.SAVE, project.copy(phoneAssistants = emptyList()))
            assertEquals("FORBIDDEN", assertThrows(ProjectRejected::class.java) {
                runBlocking { remote.files.readDocument("README.md") }
            }.code)
            assertEquals("kept", Files.readString(repo.resolve("README.md")))
        }
    }

    @Test fun `tool folders are checked on save, survive a restart and reach only that project's commands`() = runBlocking {
        val root = folder.newFolder().toPath()
        val repo = folder.newFolder("repo").toPath().toRealPath()
        val git = folder.newFolder("git", "cmd").toPath().toRealPath()
        val jdk = folder.newFolder("jdk", "bin").toPath().toRealPath()
        val owner = HostAssistant(UUID.randomUUID().toString(), "A", "model")
        ServerStore(root).use { store ->
            assertTrue(store.create(owner))
            val projects = ServerProjects(store, this, commands)
            fun add(dirs: List<String>) = projects.send(HostProjectActions.SAVE,
                HostProject(name = "", path = repo.toString(), assistants = listOf(owner.id), toolDirs = dirs))

            assertEquals("INVALID", add(listOf("cmd")).error)
            assertEquals("INVALID", add(listOf(git.resolve("absent").toString())).error)
            assertEquals("INVALID", add(listOf(Files.writeString(repo.resolve("git.exe"), "").toString())).error)
            // The same folder spelled two ways is one folder.
            assertEquals("INVALID", add(listOf(git.toString(), git.resolve("../cmd").toString())).error)
            assertEquals("INVALID", add(List(HostProject.MAX_TOOL_DIRS + 1) { folder.newFolder().toString() }).error)
            assertTrue(store.projects().isEmpty())

            val project = add(listOf(git.toString(), jdk.toString())).projects!!.single()
            assertEquals(listOf(git.toString(), jdk.toString()), project.toolDirs)
            val edited = projects.send(HostProjectActions.SAVE, project.copy(toolDirs = listOf(jdk.toString()))).projects!!.single()
            assertEquals(listOf(jdk.toString()), edited.toolDirs)
            assertEquals("INVALID", projects.send(HostProjectActions.SAVE, edited.copy(toolDirs = listOf("relative"))).error)
        }
        ServerStore(root).use { store ->
            assertEquals(listOf(jdk.toString()), store.projects().single().toolDirs)
            checkNotNull(ServerProjects(store, this, commands).targets(owner.id).single().open())
            assertEquals(listOf(listOf(jdk)), openedTools)
        }
    }
}
