package com.henry.dalapp.server

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    private fun workspace() = temp.newFolder("workspace").toPath().toRealPath()

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}
