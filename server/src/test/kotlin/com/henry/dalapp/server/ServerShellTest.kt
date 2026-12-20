package com.henry.dalapp.server

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class ServerShellTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `workspace has private file process and network views`() = runBlocking {
        assumeLinuxIsolation()
        val root = workspace()
        val sibling = temp.newFolder("other").toPath().toRealPath()
        val secret = Files.writeString(sibling.resolve("secret"), "private")
        Files.createSymbolicLink(root.resolve("escape"), secret)
        Files.createDirectory(root.resolve("code"))
        val ns = listOf("mnt", "pid", "net", "user")
        val host = ns.map { Files.readSymbolicLink(Path.of("/proc/self/ns/$it")).toString() }
        val prepared = ServerShell.workspace(root).prepareCommand(
            "set -eu; [ ! -e ../escape ]; [ ! -e ${quote(secret.toString())} ]; [ ! -e /etc/passwd ]; " +
                "[ \"\$HOME\" = /home/assistant ]; [ -z \"\${SSH_AUTH_SOCK-}\" ]; " +
                "[ ! -t 0 ]; [ ! -t 1 ]; [ ! -t 2 ]; printf owned > result; " +
                ns.joinToString("; ") { "readlink /proc/self/ns/$it" },
            relativeWorkingDir = "code",
        )
        val result = prepared.execute()
        assertEquals(result.stderr, 0, result.exitCode)
        val actual = result.stdout.lineSequence().filter { it.isNotBlank() }.toList()
        assertEquals(ns.size, actual.size)
        host.zip(actual).forEach { (outside, inside) -> assertNotEquals(outside, inside) }
        assertEquals("owned", Files.readString(root.resolve("code/result")))
        assertEquals("private", Files.readString(secret))
    }

    @Test fun `workspace cannot create even pathname unix or internet sockets`() = runBlocking {
        assumeLinuxIsolation()
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")))
        val python = """
            import errno, socket
            for family in (socket.AF_UNIX, socket.AF_INET):
                try:
                    with socket.socket(family):
                        raise AssertionError("socket was allowed")
                except PermissionError as failure:
                    assert failure.errno == errno.EPERM
        """.trimIndent()
        val result = ServerShell.workspace(workspace()).prepareCommand("python3 -c ${quote(python)}").execute()
        assertEquals(result.stderr, 0, result.exitCode)
    }

    @Test fun `explicit account scope can access files outside workspace and preserves exit code`() = runBlocking {
        assumeLinuxIsolation()
        val root = workspace()
        val outer = root.resolveSibling("account-file")
        val result = ServerShell.authorizedAccount(root)
            .prepareCommand("printf ok > ${quote(outer.toString())}; printf diagnostic >&2; exit 12").execute()
        assertEquals(result.stderr, 12, result.exitCode)
        assertEquals("diagnostic", result.stderr)
        assertEquals("ok", Files.readString(outer))
    }

    @Test fun `approval cannot run in an exchanged directory and cannot be replayed`() = runBlocking {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val root = workspace()
        val cwd = Files.createDirectory(root.resolve("code"))
        val shell = ServerShell.workspace(root)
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

    @Test fun `timeout bounds both streams and stops the workspace process tree`() = runBlocking {
        assumeLinuxIsolation()
        val root = workspace()
        val result = ServerShell.workspace(root).prepareCommand(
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

    @Test fun `cancellation kills an account child before it can continue writing`() = runBlocking {
        assumeLinuxIsolation()
        val root = workspace()
        val command = ServerShell.authorizedAccount(root).prepareCommand(
            "(printf ready > ready; sleep 2; printf bad > escaped) & wait",
        )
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

    @Test fun `missing isolation does not fall back to a host shell`() = runBlocking {
        assumeTrue(!linuxIsolationAvailable())
        val root = workspace()
        val target = root.resolve("ran")
        val prepared = ServerShell.workspace(root).prepareCommand("printf bad > ${quote(target.toString())}")
        val result = runCatching { prepared.execute() }
        assertTrue(result.isFailure || result.getOrThrow().exitCode != 0)
        assertFalse(Files.exists(target))
    }

    private fun workspace() = temp.newFolder("workspace").toPath().toRealPath()

    private fun assumeLinuxIsolation() = assumeTrue("Requires unprivileged bubblewrap namespaces", linuxIsolationAvailable())

    private fun linuxIsolationAvailable(): Boolean {
        if (System.getProperty("os.name") != "Linux" || System.getProperty("os.arch") !in setOf("amd64", "x86_64", "arm64", "aarch64")) return false
        val executable = Path.of("/usr/bin/bwrap")
        if (!Files.isExecutable(executable)) return false
        val mode = Files.getAttribute(executable, "unix:mode") as Int
        if (mode and 0xC00 != 0) return false
        val probe = ProcessBuilder(executable.toString(), "--unshare-user", "--disable-userns", "--unshare-pid",
            "--unshare-net", "--unshare-ipc", "--unshare-uts", "--die-with-parent", "--ro-bind", "/", "/", "/usr/bin/true")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        return try { probe.waitFor(3, TimeUnit.SECONDS) && probe.exitValue() == 0 }
        finally { if (probe.isAlive) probe.destroyForcibly() }
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}
