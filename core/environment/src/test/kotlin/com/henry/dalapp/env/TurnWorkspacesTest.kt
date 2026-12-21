package com.henry.dalapp.env

import com.henry.dalapp.agent.*
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class TurnWorkspacesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val commands = mutableListOf<List<Any>>()
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun ToolExecutionResult.body() = args(contentJson)
    private fun ToolExecutionResult.outputs() = localWorkspaceOutputs(AgentMessage(
        role = MessageRole.TOOL, toolName = ToolNames.WRITE, toolStatus = status, content = contentJson,
    ))

    private fun endpoint(root: File, id: String = LOCAL_WORKSPACE_ID): WorkspaceEndpoint {
        val workspace = if (id == LOCAL_WORKSPACE_ID) LocalDirectoryWorkspace(root) else
            LocalDirectoryWorkspace(root, EnvironmentStatus(id, id, EnvironmentKind.SSH_REMOTE, "/data", true))
        val shell = object : ShellExecutionPort {
            override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) =
                PreparedCommand(relativeWorkingDir.ifEmpty { "." }) {
                    commands.add(listOf(id, command, relativeWorkingDir, timeoutMs))
                    when {
                        id == "offline" -> throw IOException()
                        command == "timeout" -> ShellExecResult(-1, "", "", timedOut = true)
                        else -> ShellExecResult(0, id, "")
                    }
                }
            override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected terminal")
        }
        return WorkspaceEndpoint(workspace, shell)
    }

    @Test fun eachTurnOwnsItsDefaultAndEachDeviceOwnsItsPathsAndObservations() = runTest {
        val phone = temporary.newFolder()
        val a = temporary.newFolder()
        val b = temporary.newFolder()
        val memory = temporary.newFolder()
        a.resolve("same.md").writeText("before")
        val opened = mutableListOf<String>()
        val targets = listOf(
            RemoteTarget("a", "work", "private endpoint A") { opened += "a"; endpoint(a, "a") },
            RemoteTarget("b", "work", "private endpoint B") { opened += "b"; endpoint(b, "b") },
        )
        var selected = LOCAL_WORKSPACE_ID
        fun snapshot() = TurnWorkspaces(LocalDirectoryWorkspace(phone), selected, targets)
        val turn = snapshot()
        assertFalse(turn.description.contains("private endpoint"))
        val tools = turn.createTools(FileSpace.markdown(memory) {}).associateBy { it.definition.name }
        assertTrue(tools.values.all { "workspace" in it.definition.parametersSchema.getValue("properties").jsonObject })
        assertTrue(opened.isEmpty())
        val write = tools.getValue(ToolNames.WRITE)
        assertEquals(LOCAL_WORKSPACE_ID, write.workspaceFor(args("{}"))?.id)
        assertEquals("a", write.workspaceFor(args("""{"workspace":"a"}"""))?.id)
        assertNull(write.workspaceFor(args("""{"scope":"memory"}""")))
        assertTrue(opened.isEmpty())
        val read = tools.getValue(ToolNames.READ)
        assertEquals(JsonPrimitive("1\tbefore"), read.execute(args("""{"workspace":"a","path":"same.md"}""")).body()["content"])
        val pending = write.prepare(args("""{"path":"same.md","content":"report"}"""))
        val command = tools.getValue(ToolNames.SHELL)
        assertEquals(ToolOutcomeStatus.FAILED, command.execute(args("""{"command":"report"}""")).status)
        assertTrue(commands.isEmpty())
        val shell = command.prepare(args("""{"workspace":"a","command":"  report  ","working_dir":"src/","timeout_ms":1}"""))
        assertEquals(JsonPrimitive(LOCAL_WORKSPACE_ID), pending.preview?.get("workspace"))
        assertEquals(JsonPrimitive("private endpoint A"), shell.preview?.get("workspaceName"))
        assertEquals(JsonPrimitive(1000), shell.preview?.get("timeout_ms"))
        assertTrue(commands.isEmpty())
        selected = "b"
        val nextTurn = snapshot()
        val receipt = shell()
        assertEquals(JsonPrimitive("a"), receipt.body()["workspace"])
        assertFalse(receipt.contentJson.contains("private endpoint"))
        assertEquals(listOf(listOf("a", "report", "src", 1000L)), commands)
        val timeout = command.execute(args("""{"workspace":"a","command":"timeout"}"""))
        assertEquals(ToolOutcomeStatus.UNCONFIRMED, timeout.status)
        assertEquals(JsonPrimitive("a"), timeout.body()["workspace"])
        assertEquals(listOf("same.md"), pending().outputs())
        assertEquals("report", phone.resolve("same.md").readText())
        assertEquals(JsonPrimitive(LOCAL_WORKSPACE_ID), read.execute(args("""{"path":"same.md"}""")).body()["workspace"])
        val remote = write.execute(args("""{"workspace":"b","path":"same.md","content":"second"}"""))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, remote.status)
        assertTrue(remote.outputs().isEmpty())
        assertNotEquals(receipt.body()["workspaceName"], remote.body()["workspaceName"])
        a.resolve("same.md").writeText("changed externally")
        val stale = write.execute(args("""{"workspace":"a","path":"same.md","content":"bad"}"""))
        assertEquals(JsonPrimitive("workspace_conflict"), stale.body()["error"])
        assertEquals(JsonPrimitive("a"), stale.body()["workspace"])
        assertEquals("changed externally", a.resolve("same.md").readText())
        assertEquals("second", b.resolve("same.md").readText())
        assertEquals(listOf("a", "b"), opened)
        val next = nextTurn.createTools(FileSpace.markdown(memory) {}).associateBy { it.definition.name }
        val note = next.getValue(ToolNames.WRITE).execute(args("""{"scope":"memory","path":"same.md","content":"remember"}"""))
        assertFalse("workspace" in note.body())
        assertEquals("remember", memory.resolve("same.md").readText())
        assertEquals(listOf("a", "b"), opened)
        assertEquals(JsonPrimitive("b"), next.getValue(ToolNames.READ).execute(args("""{"path":"same.md"}""")).body()["workspace"])
    }

    @Test fun noDefaultRevocationAndFailuresNeverSelectAnotherDevice() = runTest {
        val phone = temporary.newFolder()
        val turn = TurnWorkspaces(LocalDirectoryWorkspace(phone), null, listOf(
            RemoteTarget("removed", "server") { null },
            RemoteTarget("offline", "other") { endpoint(temporary.newFolder(), "offline") },
        ))
        val tools = turn.createTools(FileSpace.markdown(temporary.newFolder()) {}).associateBy { it.definition.name }
        val write = tools.getValue(ToolNames.WRITE)
        for (extra in listOf("", "\"workspace\":null,", "\"workspace\":42,", "\"workspace\":\"unknown\",",
            "\"workspace\":\"removed\",", "\"workspace\":\"offline\",\"scope\":\"memory\",")) {
            val plan = write.prepare(args("""{${extra}"path":"x.md","content":"bad"}"""))
            assertEquals(ToolOutcomeStatus.FAILED, plan.failure?.status)
            assertNull(plan.preview)
        }
        assertFalse(phone.resolve("x.md").exists())
        val failure = tools.getValue(ToolNames.SHELL).execute(args("""{"workspace":"offline","command":"report"}"""))
        assertEquals(ToolOutcomeStatus.FAILED, failure.status)
        assertEquals(JsonPrimitive("offline"), failure.body()["workspace"])
        assertEquals("offline", commands.single().first())
        val rejected = tools.getValue(ToolNames.SHELL).execute(args("""{"workspace":"local","command":"timeout"}"""))
        assertEquals(ToolOutcomeStatus.FAILED, rejected.status)
        assertEquals(1, commands.size)
        val local = write.execute(args("""{"workspace":"local","path":"x.md","content":"ok"}"""))
        assertEquals(listOf("x.md"), local.outputs())
    }

    @Test fun manualConnectionsFailClosedBeforeLoadingAnyCredential() = runTest {
        val ssh = SshEnvironmentConfig(name = "manual", host = "unused.invalid", username = "u",
            authType = SshAuthType.PRIVATE_KEY, privateKeyPem = "invalid-private-key")
        assertFalse(ssh.toString().contains(ssh.privateKeyPem))
        val failure = runCatching { SshRemoteWorkspace(ssh).use { it.testConnection() } }.exceptionOrNull()
        assertTrue(failure is SshHostUnverified)
        val pinned = ssh.copy(assistantHostKey = "SHA256:${"A".repeat(43)}")
        assertFalse(pinned.assistantAllowed)
        assertTrue(runCatching { DalappSshHost(pinned, "SHA256:${"B".repeat(43)}") }.exceptionOrNull() is SshHostChanged)
    }

    @Test fun enrollmentRejectsLoginAndOnlyTheConfirmedKeyCanAuthenticate() {
        val key = byteArrayOf(1, 2, 3)
        val probe = AssistantHostKeys(JSch(), null)
        assertEquals(HostKeyRepository.NOT_INCLUDED, probe.check("host", key))
        val verified = AssistantHostKeys(JSch(), checkNotNull(probe.observed))
        assertEquals(HostKeyRepository.OK, verified.check("host", key))
        assertEquals(HostKeyRepository.CHANGED, verified.check("host", byteArrayOf(4, 5, 6)))
    }
}
