package com.henry.dalapp.server

import com.henry.dalapp.env.InteractiveTerminalSession
import com.henry.dalapp.env.PreparedCommand
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.collectShellProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Non-interactive PowerShell under the daemon account. A Job Object manages lifetime, not file permissions.
 * [toolDirs] are a project's registered tool folders; the assistant's own workspace has none.
 */
internal class WindowsShell(private val root: Path, private val toolDirs: List<Path> = emptyList()) : ShellExecutionPort {
    override suspend fun openInteractiveTerminal(cols: Int, rows: Int): InteractiveTerminalSession =
        throw UnsupportedOperationException("Windows shell has no interactive terminal")

    override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long): PreparedCommand =
        withContext(Dispatchers.IO) {
            require(command.isNotBlank() && '\u0000' !in command && command.length <= MAX_WINDOWS_COMMAND &&
                Charsets.UTF_16LE.newEncoder().canEncode(command)) { "Invalid PowerShell command" }
            require(root.isAbsolute && root == root.normalize() && root.parent != null)
            val relative = Path.of(relativeWorkingDir)
            require(relative.root == null && relative.none {
                val part = it.toString()
                part == ".." || (part != "." && (part.endsWith('.') || part.endsWith(' ')))
            }) { "Invalid working directory" }
            val directory = root.resolve(relative).normalize()
            val approved = WindowsPaths.withDirectory(directory) { snapshot(directory) }
            val used = AtomicBoolean()
            PreparedCommand.capturing(root.relativize(directory).toString().ifEmpty { "." }) { capture ->
                check(used.compareAndSet(false, true)) { "Prepared command was already used" }
                withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    context.ensureActive()
                    WindowsCommandProcess.launch(directory, powerShellArguments, command, toolDirs, capture) { create ->
                        WindowsPaths.withDirectory(directory) {
                            check(approved == snapshot(directory)) { "Working directory changed" }
                            context.ensureActive()
                            create()
                        }
                    }.use { process ->
                        context.ensureActive()
                        process.resume()
                        collectShellProcess(process, timeoutMs, capture, domainExitCode = {
                            if (it.isAlive) null else it.exitValue().let { code ->
                                // Windows exception statuses are unsigned DWORDs; the shared receipt uses negative for unknown.
                                if (code >= 0) code else {
                                    capture.stderr.write("\nWindows process exit status: 0x${code.toUInt().toString(16)}\n".encodeToByteArray())
                                    1
                                }
                            }
                        }) { process.stopTree() }
                    }
                }
            }
        }

    private fun snapshot(directory: Path): List<Any> = listOf(root, directory).distinct().map { path ->
        val attrs = WindowsPaths.attributes(path)
        check(attrs.isDirectory) { "Working directory must be an existing directory" }
        checkNotNull(attrs.fileKey()) { "Cannot identify working directory" }
    }
}

// A single environment value is limited to 32,767 characters on Windows. The script is not a command line.
private const val MAX_WINDOWS_COMMAND = 32_766

private val powerShellArguments = "-NoLogo -NoProfile -NonInteractive -InputFormat Text -OutputFormat Text -EncodedCommand " +
    Base64.getEncoder().encodeToString("""
        ${'$'}ProgressPreference = 'SilentlyContinue'
        ${'$'}ErrorActionPreference = 'Stop'
        ${'$'}utf8 = New-Object System.Text.UTF8Encoding(${'$'}false)
        [Console]::OutputEncoding = ${'$'}utf8
        ${'$'}OutputEncoding = ${'$'}utf8
        ${'$'}source = [Environment]::GetEnvironmentVariable('DALAPP_COMMAND')
        [Environment]::SetEnvironmentVariable('DALAPP_COMMAND', ${'$'}null)
        try {
            Set-Location -LiteralPath ([Environment]::CurrentDirectory)
            ${'$'}global:LASTEXITCODE = 0
            & ([ScriptBlock]::Create(${'$'}source))
            if (${'$'}?) { exit 0 }
            if (${'$'}LASTEXITCODE -ne 0) { exit ${'$'}LASTEXITCODE }
            exit 1
        } catch {
            [Console]::Error.WriteLine(((${'$'}_ | Out-String).TrimEnd()))
            exit 1
        }
    """.trimIndent().toByteArray(Charsets.UTF_16LE))
