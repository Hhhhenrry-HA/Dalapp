package com.henry.dalapp.server

import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.CommandCapture
import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.PreparedCommand
import com.henry.dalapp.env.SHELL_OUTPUT
import com.henry.dalapp.env.SHELL_STOP
import com.henry.dalapp.env.ShellExecResult
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.ToolNames
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** These approval/router tests never start PowerShell or install dependencies. */
class WindowsRuntimeToolTest {
    private val inspect = buildJsonObject { put("action", "inspect") }
    private val prepare = buildJsonObject { put("action", "prepare_office") }

    @Test fun `inspection has a fixed launch and installation uses explicit approval and the same receipt`() = runBlocking {
        var launched = 0
        val port = RecordingShell { capture ->
            launched++
            capture.stderr.write("缺少办公依赖".encodeToByteArray())
            ShellExecResult(13, "", "缺少办公依赖")
        }
        val session = CommandSession()
        try {
            val tools = createWindowsCommandTools(port, session).associateBy { it.definition.name }
            assertEquals(setOf(ToolNames.SHELL, SHELL_OUTPUT, SHELL_STOP, "workspace_runtime"), tools.keys)
            tools.values.forEach { assertSame(session, it.turnWork) }
            val runtime = tools.getValue("workspace_runtime")
            assertTrue(runtime.requiresApproval(ApprovalMode.ASK))
            assertFalse(runtime.requiresApproval(ApprovalMode.AUTO))
            for (invalid in listOf(
                buildJsonObject { put("action", JsonNull) },
                buildJsonObject { put("action", "inspect; stop") },
                buildJsonObject { put("action", "prepare_office"); put("workspace", "another") },
                buildJsonObject { put("action", "prepare_office"); put("index", "https://example.invalid/") },
            )) assertEquals(ToolOutcomeStatus.FAILED, runtime.prepare(invalid).failure?.status)
            assertTrue(port.prepared.isEmpty())

            val default = runtime.prepare(buildJsonObject {})
            val inspection = runtime.prepare(inspect)
            val install = runtime.prepare(prepare)
            assertEquals(default.preview, inspection.preview)
            assertFalse(inspection.requiresExplicitApproval)
            assertTrue(install.requiresExplicitApproval)
            assertEquals(0, launched)
            assertEquals(listOf(30_000L, 30_000L, 300_000L), port.prepared.map { it.timeout })
            assertNotEquals(port.prepared.first().command, port.prepared.last().command)
            val preview = requireNotNull(install.preview)
            assertEquals(JsonPrimitive(port.prepared.last().command), preview["command"])
            assertEquals(JsonPrimitive("."), preview["working_dir"])

            val result = install()
            assertEquals(ToolOutcomeStatus.FAILED, result.status)
            val receipt = result.contentJson.body()
            val page = tools.getValue(SHELL_OUTPUT).execute(buildJsonObject {
                put("command_id", receipt.getValue("command_id")); put("stream", "stderr")
            }).contentJson.body()
            assertEquals(JsonPrimitive(13), page["exitCode"])
            assertEquals(JsonPrimitive("缺少办公依赖"), page["text"])
            assertEquals(1, launched)
        } finally {
            session.close()
            session.awaitClosed()
        }
    }

    @Test fun `a running setup fences workspace commands and shell stop reaches the same invocation`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val port = RecordingShell { capture ->
            try {
                capture.started()
                started.complete(Unit)
                awaitCancellation()
            } finally { stopped.complete(Unit) }
        }
        val session = CommandSession()
        try {
            val tools = createWindowsCommandTools(port, session).associateBy { it.definition.name }
            val receipt = CompletableDeferred<JsonObject>()
            val call = launch { receipt.complete(tools.getValue("workspace_runtime").execute(prepare).contentJson.body()) }
            withTimeout(10_000) {
                started.await()
                val conflict = tools.getValue(ToolNames.SHELL).prepare(buildJsonObject { put("command", "exit 0") }).failure
                assertEquals(ToolOutcomeStatus.FAILED, conflict?.status)
                val held = requireNotNull(conflict).contentJson.body()
                val id = held.getValue("command_id")
                val stop = tools.getValue(SHELL_STOP).execute(buildJsonObject { put("command_id", id) }).contentJson.body()
                assertEquals(JsonPrimitive("stopped"), stop["state"])
                assertEquals(JsonPrimitive(true), stop["terminationConfirmed"])
                stopped.await()
                assertEquals(id, receipt.await()["command_id"])
                call.join()
            }
            assertEquals(1, port.prepared.size)
        } finally {
            session.close()
            session.awaitClosed()
        }
    }

    private data class Launch(val command: String, val timeout: Long)
    private class RecordingShell(private val run: suspend (CommandCapture) -> ShellExecResult) : ShellExecutionPort {
        val prepared = mutableListOf<Launch>()
        override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long): PreparedCommand {
            require(relativeWorkingDir.isEmpty())
            prepared += Launch(command, timeoutMs)
            return PreparedCommand.capturing(".", run)
        }
        override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("No interactive session")
    }

    private fun String.body() = Json.parseToJsonElement(this).jsonObject
}
