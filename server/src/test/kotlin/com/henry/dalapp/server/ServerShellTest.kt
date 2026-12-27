package com.henry.dalapp.server

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class ServerShellTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun linux() = assumeTrue(System.getProperty("os.name") == "Linux")

    @Test fun `commands run as the account from the workspace and keep the exit code`() = runBlocking {
        val root = workspace()
        val outer = root.resolveSibling("account-file")
        val result = ServerShell(root)
            .prepareCommand("printf ok > ${quote(outer.toString())}; pwd; printf diagnostic >&2; exit 12").execute()
        assertEquals(result.stderr, 12, result.exitCode)
        assertEquals("diagnostic", result.stderr)
        assertEquals(root.toString(), result.stdout.trim())
        assertEquals("ok", Files.readString(outer))
    }

    @Test fun `approval cannot run in an exchanged directory and cannot be replayed`() = runBlocking {
        val root = workspace()
        val cwd = Files.createDirectory(root.resolve("code"))
        val shell = ServerShell(root)
        assertTrue(runCatching { shell.prepareCommand("true", "../other") }.isFailure)
        val pending = shell.prepareCommand("printf bad > result", "code")
        assertEquals("code", pending.directory)
        Files.move(cwd, cwd.resolveSibling("original"))
        Files.createDirectory(cwd)
        assertTrue(runCatching { pending.execute() }.isFailure)
        Files.delete(cwd)
        Files.move(cwd.resolveSibling("original"), cwd)
        assertTrue(runCatching { pending.execute() }.isFailure)
        assertFalse(Files.exists(cwd.resolve("result")))
        assertTrue(runCatching { shell.openInteractiveTerminal() }.isFailure)
    }

    @Test fun `timeout bounds both streams and stops the process tree`() = runBlocking {
        val root = workspace()
        val result = ServerShell(root).prepareCommand(
            "(sleep 2; printf bad > escaped) & " +
                "head -c 100000 /dev/zero | tr '\\000' X; " +
                "head -c 100000 /dev/zero | tr '\\000' Y >&2; wait",
            timeoutMs = 1_000,
        ).execute()
        assertTrue(result.stderr, result.timedOut)
        assertEquals(-1, result.exitCode)
        assertTrue(result.stdout.startsWith("X"))
        assertTrue(result.stderr.startsWith("Y"))
        assertTrue(result.stdout.length < 41_000)
        assertTrue(result.stderr.length < 21_000)
        delay(1_250)
        assertFalse(Files.exists(root.resolve("escaped")))
    }

    @Test fun `cancellation kills a child before it can continue writing`() = runBlocking {
        val root = workspace()
        val command = ServerShell(root).prepareCommand("(printf ready > ready; sleep 2; printf bad > escaped) & wait")
        val running = launch { command.execute() }
        try {
            withTimeout(5_000) { while (!Files.exists(root.resolve("ready"))) delay(10) }
        } finally {
            running.cancelAndJoin()
        }
        delay(2_100)
        assertTrue(running.isCancelled)
        assertFalse(Files.exists(root.resolve("escaped")))
    }

    @Test fun `shell exit reaps its orphaned background process without touching another command`() = runBlocking {
        val root = workspace()
        val independent = launch {
            val result = ServerShell(root).prepareCommand(
                "printf ready > other-ready; while [ ! -e release ]; do sleep .02; done; printf survived > other-finished"
            ).execute()
            assertEquals(0, result.exitCode)
        }
        try {
            withTimeout(5_000) { while (!Files.exists(root.resolve("other-ready"))) delay(10) }
            val result = ServerShell(root).prepareCommand(
                "(printf ready > child-ready; while [ ! -e release ]; do sleep .02; done; printf bad > escaped) " +
                    ">/dev/null 2>&1 & printf '%s' \"\$!\" > child-pid; " +
                    "while [ ! -e child-ready ]; do sleep .02; done; printf done; exit 17"
            ).execute()
            assertEquals(17, result.exitCode)
            assertEquals("done", result.stdout)
            val child = Files.readString(root.resolve("child-pid")).toLong()
            val live = try {
                Files.readString(java.nio.file.Path.of("/proc/$child/stat")).substringAfterLast(") ").first() !in "ZXx"
            } catch (_: java.nio.file.NoSuchFileException) { false }
            assertFalse("orphan child is still live", live)
            Files.createFile(root.resolve("release"))
            withTimeout(5_000) { independent.join() }
            assertEquals("survived", Files.readString(root.resolve("other-finished")))
            assertFalse(Files.exists(root.resolve("escaped")))
        } finally {
            // Unblock an orphan even if a regression breaks process cleanup.
            if (!Files.exists(root.resolve("release"))) Files.createFile(root.resolve("release"))
            independent.cancelAndJoin()
        }
    }

    @Test fun `VPS tool yields without relaunch and reads output from the original process`() = runBlocking {
        val root = workspace()
        val session = com.henry.dalapp.env.CommandSession()
        try {
            val tools = serverPlatform.commands.run { ownTools(shell.open(root, emptyList()), session) }.associateBy { it.definition.name }
            val shell = tools.getValue(com.henry.dalapp.env.ToolNames.SHELL)
            val start = shell.execute(buildJsonObject {
                put("command", "printf x >> launches; printf first; while [ ! -e continue ]; do sleep .02; done; printf last")
                put("wait_ms", 0)
            }).contentJson.body()
            assertEquals("running", start.getValue("state").jsonPrimitive.content)
            val id = start.getValue("command_id").jsonPrimitive.content
            withTimeout(5_000) { while (!Files.exists(root.resolve("launches"))) delay(10) }
            Files.createFile(root.resolve("continue"))
            val pending = tools.getValue(com.henry.dalapp.env.SHELL_OUTPUT)
            val read = pending.execute(buildJsonObject { put("command_id", id); put("wait_ms", 5_000) }).contentJson.body()
            assertEquals("exited", read.getValue("state").jsonPrimitive.content)
            assertEquals("firstlast", read.getValue("text").jsonPrimitive.content)
            assertEquals("x", Files.readString(root.resolve("launches")))
        } finally {
            session.close()
            session.awaitClosed()
        }
    }

    private fun String.body() = Json.parseToJsonElement(this).jsonObject

    private fun workspace() = temp.newFolder("workspace").toPath().toRealPath()

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}
