package com.henry.dalapp.server

import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LinuxRuntimeToolTest {
    private val inspect = buildJsonObject { put("action", "inspect") }
    private val install = buildJsonObject { put("action", "prepare_office") }

    private class Commands(private val result: suspend (CommandCapture) -> ShellExecResult) : ShellExecutionPort {
        val prepared = mutableListOf<String>()
        override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long): PreparedCommand {
            require(relativeWorkingDir.isEmpty())
            prepared += command
            return PreparedCommand.capturing(".", result)
        }
        override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected interactive session")
    }

    @Test fun `runtime approval covers a fixed server command and a failed install stays failed`() = runBlocking {
        var launched = 0
        val port = Commands { capture ->
            launched++
            capture.stderr.write("unavailable".encodeToByteArray())
            ShellExecResult(12, "", "unavailable")
        }
        val session = CommandSession()
        try {
            val tools = createLinuxCommandTools(port, session).associateBy { it.definition.name }
            val tool = tools.getValue("workspace_runtime")
            assertSame(session, tool.turnWork)
            assertTrue(tool.requiresApproval(ApprovalMode.ASK))
            assertFalse(tool.requiresApproval(ApprovalMode.AUTO))
            for (args in listOf(
                buildJsonObject { put("action", JsonNull) },
                buildJsonObject { put("action", "prepare_office; sh") },
                buildJsonObject { put("action", "prepare_office"); put("command", "true") },
                buildJsonObject { put("workspace", "another") },
            )) assertEquals(ToolOutcomeStatus.FAILED, tool.prepare(args).failure?.status)
            assertTrue(port.prepared.isEmpty())
            val default = tool.prepare(JsonObject(emptyMap()))
            val check = tool.prepare(inspect)
            assertFalse(check.requiresExplicitApproval)
            assertEquals(default.preview, check.preview)
            val preparation = tool.prepare(install)
            assertTrue(preparation.requiresExplicitApproval)
            val preview = requireNotNull(preparation.preview)
            assertEquals(port.prepared.last(), preview.getValue("command").jsonPrimitive.content)
            assertNotEquals(port.prepared.first(), port.prepared.last())
            assertEquals(0, launched)
            val result = preparation()
            assertEquals(ToolOutcomeStatus.FAILED, result.status)
            val receipt = Json.parseToJsonElement(result.contentJson).jsonObject
            val page = tools.getValue(SHELL_OUTPUT).execute(buildJsonObject {
                put("command_id", receipt.getValue("command_id")); put("stream", "stderr")
            })
            val body = Json.parseToJsonElement(page.contentJson).jsonObject
            assertEquals(JsonPrimitive(12), body["exitCode"])
            assertEquals(JsonPrimitive("unavailable"), body["text"])
            assertEquals(1, launched)
        } finally {
            session.close()
            session.awaitClosed()
        }
    }

    @Test fun `running setup blocks other commands and cancellation reaches the original operation`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val port = Commands { capture ->
            capture.started()
            entered.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        }
        val session = CommandSession()
        try {
            val tools = createLinuxCommandTools(port, session).associateBy { it.definition.name }
            val operation = launch { tools.getValue("workspace_runtime").execute(install) }
            withTimeout(5_000) {
                entered.await()
                val conflict = tools.getValue(ToolNames.SHELL).prepare(buildJsonObject { put("command", "true") })
                assertEquals(ToolOutcomeStatus.FAILED, conflict.failure?.status)
                assertEquals(1, port.prepared.size)
                operation.cancelAndJoin()
                stopped.await()
            }
        } finally {
            session.close()
            session.awaitClosed()
        }
    }
}
