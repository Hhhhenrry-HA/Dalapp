package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeReadEditGrepGlobRoundTripInsideWorkspace() = runTest {
        val workspace = LocalDirectoryWorkspace(tempFolder.newFolder("ws"))
        val tools = workspace.createTools().associateBy { it.definition.name }

        val writeRes = tools[ToolNames.WRITE]!!.execute(
            buildJsonObject {
                put("path", JsonPrimitive("notes/todo.md"))
                put("content", JsonPrimitive("line1\nhello dalapp\nline3"))
            },
        )
        assertEquals(ToolOutcomeStatus.SUCCEEDED, writeRes.status)
        assertEquals("notes/todo.md", localWorkspaceOutput(receipt(ToolNames.WRITE, writeRes)))

        val readRes = tools[ToolNames.READ]!!.execute(
            buildJsonObject {
                put("path", JsonPrimitive("notes/todo.md"))
                put("offset", JsonPrimitive(2))
                put("limit", JsonPrimitive(1))
            },
        )
        assertEquals(ToolOutcomeStatus.SUCCEEDED, readRes.status)
        assertTrue(readRes.contentJson.contains("2: hello dalapp"))

        val editRes = tools[ToolNames.EDIT]!!.execute(
            buildJsonObject {
                put("path", JsonPrimitive("notes/todo.md"))
                put("old_string", JsonPrimitive("hello dalapp"))
                put("new_string", JsonPrimitive("hello native dalapp"))
            },
        )
        assertEquals(ToolOutcomeStatus.SUCCEEDED, editRes.status)
        val editReceipt = receipt(ToolNames.EDIT, editRes)
        assertEquals("notes/todo.md", localWorkspaceOutput(editReceipt))
        assertNull(localWorkspaceOutput(editReceipt.copy(content = """{"ok":true,"path":"notes/todo.md"}""")))
        assertNull(localWorkspaceOutput(editReceipt.copy(role = MessageRole.ASSISTANT)))
        assertNull(localWorkspaceOutput(editReceipt.copy(toolName = ToolNames.SHELL)))
        assertNull(localWorkspaceOutput(editReceipt.copy(toolStatus = ToolOutcomeStatus.FAILED)))

        val grepRes = tools[ToolNames.GREP]!!.execute(
            buildJsonObject { put("pattern", JsonPrimitive("native dalapp")) },
        )
        assertTrue(grepRes.contentJson.contains("notes/todo.md"))

        val globRes = tools[ToolNames.GLOB]!!.execute(
            buildJsonObject { put("pattern", JsonPrimitive("*.md")) },
        )
        assertTrue(globRes.contentJson.contains("notes/todo.md"))
    }

    private fun receipt(toolName: String, result: ToolExecutionResult) = AgentMessage(
        role = MessageRole.TOOL,
        toolName = toolName,
        toolStatus = result.status,
        content = result.contentJson,
    )

    @Test(expected = SecurityException::class)
    fun pathTraversalOutsideWorkspaceIsBlocked() {
        val workspace = LocalDirectoryWorkspace(tempFolder.newFolder("sandbox"))
        workspace.resolveSafePath("../../etc/passwd")
    }
}
