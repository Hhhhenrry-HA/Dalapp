package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class ServerMcpTest {
    @Test fun estimatesHaveNoExecutionRightsAndOnlySuccessfulDiscoveryForThisGrantCounts() = runTest {
        val model = ModelPreset(name = "Fixture", model = "fixture", supportsTools = true)
        val service = McpServerConfig(id = "one", name = "One", url = "https://one.invalid/mcp")
        val bad = service.copy(id = "bad")
        val off = service.copy(id = "off", enabled = false)
        var grants = listOf(bad, service, off).associate { it.id to Revision(1L, it) }
        val opened = mutableListOf<String>()
        var broken = false
        var calls = 0
        var closed = 0
        val mcp = ServerMcp(ServerMcpFactory { server ->
            opened += server.id
            if (server == bad) throw IOException()
            object : ServerMcpSession {
                override suspend fun tools(current: () -> Boolean): List<AgentTool> {
                    if (broken) throw IOException()
                    return listOf(object : AgentTool {
                        override val definition = ToolDefinition("mcp__run", "run", buildJsonObject {}, readOnly = false)
                        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                            if (current()) calls++
                            return ToolExecutionResult(if (current()) ToolOutcomeStatus.SUCCEEDED else ToolOutcomeStatus.FAILED, "{}")
                        }
                    })
                }
                override fun close() { closed++ }
            }
        }) { grants }
        val sessions = mutableListOf<ServerMcpSession>()
        try {
            assertTrue(mcp.tools(model, false, grants, sessions).isEmpty())
            assertTrue(mcp.tools(model.copy(supportsTools = false), true, grants, sessions).isEmpty())
            assertTrue(opened.isEmpty())
            val live = mcp.tools(model, true, grants, sessions).single()
            val estimate = mcp.tools(model, false, grants, sessions).single()
            assertEquals(listOf("bad", "one"), opened)
            assertEquals(live.definition, estimate.definition)
            val args = buildJsonObject {}
            assertEquals(ToolOutcomeStatus.FAILED, estimate.execute(args).status)
            val pending = live.prepare(args)
            grants = grants + (service.id to Revision(3L, service))
            assertEquals(ToolOutcomeStatus.FAILED, pending().status)
            assertTrue(mcp.tools(model, false, grants, sessions).isEmpty())
            assertEquals(0, calls)
            assertEquals(ToolOutcomeStatus.SUCCEEDED, mcp.tools(model, true, grants, sessions).single().execute(args).status)
            assertEquals(1, calls)
            broken = true
            assertTrue(mcp.tools(model, true, grants, sessions).isEmpty())
            assertTrue(mcp.tools(model, false, grants, sessions).isEmpty())
        } finally {
            sessions.forEach { it.close() }
        }
        assertEquals(3, closed)
    }
}
