package com.henry.dalapp.env

import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalShellContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `local shell executes command inside workspace and returns stdout`() = runTest {
        val root = tempFolder.newFolder("ws")
        val port = LocalShellPort(root)
        val res = port.prepareCommand("echo dalapp_m2_ok").execute()
        assertEquals(0, res.exitCode)
        assertTrue(res.stdout.contains("dalapp_m2_ok"))
    }

    @Test(expected = SecurityException::class)
    fun `local shell blocks working directory traversal outside workspace`() = runTest {
        val root = tempFolder.newFolder("ws")
        val port = LocalShellPort(root)
        port.prepareCommand("echo nope", relativeWorkingDir = "../../outside")
    }

    @Test
    fun `a directory substituted during approval cannot redirect the command`() = runTest {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '/')
        val root = tempFolder.newFolder("ws")
        val port = LocalShellPort(root)
        val pending = port.prepareCommand("echo unexpected > result", relativeWorkingDir = "report")
        val directory = root.resolve("report")
        assertTrue(!directory.exists())
        val other = tempFolder.newFolder("other")
        java.nio.file.Files.createSymbolicLink(directory.toPath(), other.toPath())
        assertTrue(runCatching { pending.execute() }.exceptionOrNull() is SecurityException)
        assertTrue(!other.resolve("result").exists())
    }

    @Test
    fun `shell agent tool rejects empty command and executes valid command`() = runTest {
        val root = tempFolder.newFolder("ws")
        CommandSession().use { session ->
            val tool = createCommandTools(LocalShellPort(root), session).single { it.definition.name == ToolNames.SHELL }

            val emptyRes = tool.execute(buildJsonObject { put("command", JsonPrimitive("   ")) })
            assertEquals(ToolOutcomeStatus.FAILED, emptyRes.status)

            val okRes = tool.execute(buildJsonObject { put("command", JsonPrimitive("echo tool_ok")) })
            assertEquals(ToolOutcomeStatus.SUCCEEDED, okRes.status)
            assertEquals("tool_ok", kotlinx.serialization.json.Json.parseToJsonElement(okRes.contentJson).jsonObject.getValue("stdout").jsonPrimitive.content.trim())
        }
    }
}
