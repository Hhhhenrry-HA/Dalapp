package com.henry.dalapp.server

import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.SHELL_OUTPUT
import com.henry.dalapp.env.SHELL_STOP
import com.henry.dalapp.env.ToolNames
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
import java.nio.file.Path
import java.util.Base64

class WindowsShellTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun windows() = assumeTrue(System.getProperty("os.name").startsWith("Windows") &&
        System.getProperty("os.arch") in setOf("amd64", "aarch64", "x86_64"))

    @Test fun `noninteractive process uses the literal directory separate UTF8 streams and the exact exit code`() = runBlocking {
        val root = workspace()
        val cwd = Files.createDirectory(root.resolve("中文 [project]"))
        val result = WindowsShell(root).prepareCommand("""
            [Console]::Write((Get-Location).ProviderPath)
            [Console]::Error.Write('完成 🚀')
            if ([Console]::Read() -ne -1 -or ${'$'}env:DALAPP_COMMAND) { exit 95 }
            exit 17
        """.trimIndent(), cwd.fileName.toString()).execute()
        assertEquals(result.stderr, 17, result.exitCode)
        assertEquals(cwd.toString(), result.stdout)
        assertEquals("完成 🚀", result.stderr)
    }

    // A JVM on a pipe otherwise encodes with the ANSI code page, so javac and Gradle messages on Chinese Windows were unreadable.
    @Test fun `a JVM child writes both streams as UTF8`() = runBlocking {
        val root = workspace()
        Files.writeString(root.resolve("Hi.java"),
            "public class Hi { public static void main(String[] a) { System.out.print(\"中文\"); System.err.print(\"错误\"); } }")
        val java = Path.of(System.getProperty("java.home"), "bin")
        val result = WindowsShell(root, listOf(java)).prepareCommand("java Hi.java").execute()
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("中文", result.stdout)
        assertTrue(result.stderr, result.stderr.endsWith("错误"))
    }

    @Test fun `a failed PowerShell operation reports failure without mixing stdout and stderr`() = runBlocking {
        val result = WindowsShell(workspace()).prepareCommand("[Console]::Write('before'); throw '命令失败'").execute()
        assertEquals(result.stderr, 1, result.exitCode)
        assertEquals("before", result.stdout)
        assertTrue(result.stderr, result.stderr.contains("命令失败"))
    }

    @Test fun `approval cannot run against a swapped directory or be reused`() = runBlocking {
        val root = workspace()
        val cwd = Files.createDirectory(root.resolve("code"))
        val shell = WindowsShell(root)
        assertTrue(runCatching { shell.prepareCommand("exit", "../other") }.isFailure)
        assertTrue(runCatching { shell.prepareCommand("exit", "C:code") }.isFailure)
        assertTrue(runCatching { shell.prepareCommand("exit", "code.") }.isFailure)
        val pending = shell.prepareCommand("[IO.File]::WriteAllText('unexpected', 'bad')", "code")
        assertEquals("code", pending.directory)
        val original = Files.move(cwd, cwd.resolveSibling("original"))
        Files.createDirectory(cwd)
        assertTrue(runCatching { pending.execute() }.isFailure)
        assertFalse(Files.exists(cwd.resolve("unexpected")))
        Files.delete(cwd)
        Files.move(original, cwd)
        assertTrue(runCatching { pending.execute() }.isFailure)
        assertFalse(Files.exists(cwd.resolve("unexpected")))
        assertTrue(runCatching { shell.openInteractiveTerminal() }.isFailure)
    }

    @Test fun `a directory junction cannot be approved as the working directory`() = runBlocking {
        val root = workspace()
        val target = temp.newFolder("other").toPath().toRealPath()
        val junction = root.resolve("junction")
        val cmd = Path.of(checkNotNull(System.getenv("SystemRoot")), "System32", "cmd.exe")
        val setup = ProcessBuilder(cmd.toString(), "/d", "/c", "mklink", "/J", junction.toString(), target.toString())
            .redirectErrorStream(true).start()
        assertTrue("mklink did not exit", setup.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(setup.inputStream.bufferedReader().use { it.readText() }, 0, setup.exitValue())
        try {
            assertTrue(runCatching { WindowsShell(root).prepareCommand("exit", "junction") }.isFailure)
        } finally {
            Files.delete(junction)
        }
    }

    @Test fun `timeout bounds both streams and confirms the Job was emptied`() = runBlocking {
        val root = workspace()
        val session = CommandSession()
        try {
            val tools = createWindowsCommandTools(WindowsShell(root), session).associateBy { it.definition.name }
            val args = buildJsonObject {
                put("command", "${startChild()}\n[Console]::Write(('X' * 100000))\n[Console]::Error.Write(('Y' * 100000))\nStart-Sleep -Seconds 120")
                // A cold runner needs seconds just to start Windows PowerShell before the first write.
                put("timeout_ms", 20_000)
                put("wait_ms", 40_000)
            }
            val result = tools.getValue(ToolNames.SHELL).execute(args).contentJson.body()
            assertEquals(result.toString(), JsonPrimitive("timed_out"), result["state"])
            assertEquals(JsonPrimitive(true), result["terminationConfirmed"])
            assertTrue(result.getValue("stdout").jsonPrimitive.content.startsWith("XXXXX"))
            assertTrue(result.getValue("stderr").jsonPrimitive.content.startsWith("YYYYY"))
            assertFalse(isAlive(childPid(root)))
        } finally {
            session.close()
            session.awaitClosed()
        }
    }

    @Test fun `cancellation stops the child before the prepared command returns`() = runBlocking {
        val root = workspace()
        val command = WindowsShell(root).prepareCommand("${startChild()}\nStart-Sleep -Seconds 120")
        val running = launch { command.execute() }
        val pid = try { childPid(root) } finally { running.cancelAndJoin() }
        assertTrue(running.isCancelled)
        assertFalse(isAlive(pid))
    }

    @Test fun `normal and abrupt exit both reap background children without affecting a separate command`() = runBlocking {
        val root = workspace()
        val sibling = Files.createDirectory(root.resolve("separate"))
        val session = CommandSession()
        try {
            val tools = createWindowsCommandTools(WindowsShell(root), session).associateBy { it.definition.name }
            val unrelated = tools.getValue(ToolNames.SHELL).execute(buildJsonObject {
                put("command", "[Console]::Write('separate'); Start-Sleep -Seconds 600")
                put("timeout_ms", 600_000)
                put("working_dir", "separate")
                put("wait_ms", 0)
            }).contentJson.body().getValue("command_id")
            assertTrue(Files.isDirectory(sibling))
            val shell = WindowsShell(root)
            val normal = shell.prepareCommand("${startChild()}\n[Console]::Write('done'); exit 23").execute()
            assertEquals(normal.stderr, 23, normal.exitCode)
            assertEquals("done", normal.stdout)
            assertFalse(isAlive(childPid(root)))
            Files.delete(root.resolve("child-pid"))
            val abrupt = shell.prepareCommand("${startChild()}\nStop-Process -Id ${'$'}PID -Force").execute()
            assertFalse(abrupt.timedOut)
            assertTrue(abrupt.stderr, abrupt.exitCode >= 0)
            assertFalse(isAlive(childPid(root)))
            val id = buildJsonObject { put("command_id", unrelated) }
            val active = tools.getValue(SHELL_OUTPUT).execute(id).contentJson.body()
            assertEquals(JsonPrimitive("running"), active["state"])
            val stopped = tools.getValue(SHELL_STOP).execute(id).contentJson.body()
            assertEquals(JsonPrimitive("stopped"), stopped["state"])
            assertEquals(JsonPrimitive(true), stopped["terminationConfirmed"])
        } finally {
            session.close()
            session.awaitClosed()
        }
    }

    private fun workspace(): Path = temp.newFolder("workspace").toPath().toRealPath()
    private fun String.body() = Json.parseToJsonElement(this).jsonObject

    private fun isAlive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
    private suspend fun childPid(directory: Path): Long = withTimeout(60_000) {
        val marker = directory.resolve("child-pid")
        while (!Files.exists(marker) || Files.size(marker) == 0L) delay(10)
        Files.readString(marker).trim().toLong()
    }

    private fun startChild(): String {
        val sleep = Base64.getEncoder().encodeToString("Start-Sleep -Seconds 120".toByteArray(Charsets.UTF_16LE))
        return """
            ${'$'}exe = Join-Path ${'$'}PSHOME 'powershell.exe'
            ${'$'}child = Start-Process -FilePath ${'$'}exe -ArgumentList '-NoProfile -NonInteractive -EncodedCommand $sleep' -WindowStyle Hidden -PassThru
            [IO.File]::WriteAllText('child-pid', [string]${'$'}child.Id)
        """.trimIndent()
    }
}
