package com.henry.dalapp.server

import com.henry.dalapp.env.InteractiveTerminalSession
import com.henry.dalapp.env.PreparedCommand
import com.henry.dalapp.env.ShellExecResult
import com.henry.dalapp.env.ShellExecutionPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One non-interactive Linux command. The caller owns authorization and cancels in-flight work on revocation. */
internal object ServerShell {
    fun workspace(workspaceRoot: Path): ShellExecutionPort = LinuxShell(workspaceRoot, account = false)

    /** Only construct this after explicit authorization to act as the daemon's Linux account. */
    fun authorizedAccount(workspaceRoot: Path): ShellExecutionPort = LinuxShell(workspaceRoot, account = true)
}

private class LinuxShell(private val root: Path, private val account: Boolean) : ShellExecutionPort {
    override suspend fun openInteractiveTerminal(cols: Int, rows: Int): InteractiveTerminalSession =
        throw UnsupportedOperationException("Server shell has no interactive terminal")

    override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long): PreparedCommand =
        withContext(Dispatchers.IO) {
            require(command.isNotBlank() && '\u0000' !in command)
            require(root.isAbsolute && root == root.normalize() && root.parent != null)
            val relative = Path.of(relativeWorkingDir)
            require(!relative.isAbsolute && relative.none { it.toString() == ".." }) { "Invalid working directory" }
            val directory = root.resolve(relative).normalize()
            val approved = listOf(snapshot(root), snapshot(directory))
            val used = AtomicBoolean()
            PreparedCommand(root.relativize(directory).toString().ifEmpty { "." }) {
                check(used.compareAndSet(false, true)) { "Prepared command was already used" }
                withContext(Dispatchers.IO) {
                    check(approved == listOf(snapshot(root), snapshot(directory))) { "Working directory changed" }
                    launchCommand(root, directory, command, timeoutMs.coerceIn(1_000L, 120_000L), account)
                }
            }
        }

    private fun snapshot(path: Path): Any = try {
        check(path.toRealPath() == path) { "Working directory is an alias" }
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attrs.isDirectory) { "Working directory must be an existing directory" }
        checkNotNull(attrs.fileKey()) { "Cannot identify working directory" }
    } catch (_: IOException) {
        throw IOException("Cannot access the selected working directory")
    }
}

private const val BWRAP = "/usr/bin/bwrap"
private const val SHELL = "/bin/sh"
private const val SANDBOX_WORKSPACE = "/workspace"
private const val SANDBOX_HOME = "/home/assistant"
private const val WORKSPACE_PATH = "/usr/bin:/bin"
private const val ACCOUNT_PATH = "/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin"
private val workspaceToolchain = listOf("/usr/bin", "/usr/lib", "/usr/lib64", "/usr/libexec", "/usr/share/git-core", "/bin", "/lib", "/lib64")

private suspend fun launchCommand(root: Path, directory: Path, command: String, timeoutMs: Long, account: Boolean): ShellExecResult {
    check(System.getProperty("os.name") == "Linux") { "Server command isolation requires Linux" }
    requireTrustedExecutable(BWRAP)
    requireTrustedExecutable(SHELL)
    val filter = if (account) null else workspaceSeccomp()
    val mounts = if (account) emptyList() else workspaceToolchain.mapNotNull { destination ->
        val path = Path.of(destination)
        if (!Files.exists(path, NOFOLLOW_LINKS)) null else {
            val source = path.toRealPath()
            check(source.toString() in workspaceToolchain && Files.isDirectory(source)) { "Unexpected system toolchain layout" }
            requireTrustedPath(source)
            source to destination
        }
    }
    if (!account) requireNoNestedMounts(mounts.map { it.first } + listOf(root))
    val args = buildList {
        // Fixed launcher only bridges the filter over fd 3; no user string is evaluated by this host shell.
        if (filter != null) addAll(listOf(SHELL, "-c", "exec 3<&0 </dev/null; exec \"\$@\"", "dalapp-filter"))
        addAll(listOf(BWRAP, "--unshare-user", "--disable-userns", "--unshare-pid", "--die-with-parent",
            "--new-session", "--cap-drop", "ALL", "--clearenv"))
        if (account) {
            addAll(listOf("--bind", "/", "/", "--dev", "/dev", "--chdir", directory.toString(),
                "--setenv", "HOME", System.getProperty("user.home"), "--setenv", "PATH", ACCOUNT_PATH))
        } else {
            addAll(listOf("--unshare-net", "--unshare-ipc", "--unshare-uts", "--proc", "/proc", "--remount-ro", "/proc",
                "--dev", "/dev", "--tmpfs", "/tmp", "--dir", SANDBOX_HOME))
            for ((source, destination) in mounts) addAll(listOf("--ro-bind", source.toString(), destination))
            val cwd = Path.of(SANDBOX_WORKSPACE).resolve(root.relativize(directory)).toString()
            addAll(listOf("--bind", root.toString(), SANDBOX_WORKSPACE, "--chdir", cwd,
                "--setenv", "HOME", SANDBOX_HOME, "--setenv", "PATH", WORKSPACE_PATH, "--seccomp", "3"))
        }
        addAll(listOf("--setenv", "LANG", "C.UTF-8", "--", SHELL, "-c", command))
    }
    val stdout = CommandOutput(40_000)
    val stderr = CommandOutput(20_000)
    val start = System.nanoTime()
    currentCoroutineContext().ensureActive()
    val process = try {
        ProcessBuilder(args).directory(Path.of("/").toFile()).apply { environment().clear() }.start()
    } catch (_: IOException) {
        throw IOException("Cannot start isolated command")
    }
    try {
        process.outputStream.use { if (filter != null) it.write(filter) }
        while (true) {
            currentCoroutineContext().ensureActive()
            stdout.drain(process.inputStream)
            stderr.drain(process.errorStream)
            if (!process.isAlive) {
                stdout.drain(process.inputStream)
                stderr.drain(process.errorStream)
                return ShellExecResult(process.exitValue(), stdout.text(), stderr.text())
            }
            if (System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(timeoutMs)) {
                return ShellExecResult(-1, stdout.text(), stderr.text(), timedOut = true)
            }
            delay(10)
        }
    } catch (_: IOException) {
        currentCoroutineContext().ensureActive()
        // Launch succeeded but the bridge did not confirm an exit; the tool treats -1 as unconfirmed.
        return ShellExecResult(-1, stdout.text(), stderr.text())
    } finally {
        // Bubblewrap's PID-namespace init dies with its parent; exiting that init kills the namespace's children.
        if (process.isAlive) {
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
        }
    }
}

private fun requireTrustedExecutable(value: String) {
    val path = Path.of(value)
    val resolved = try { path.toRealPath() } catch (_: IOException) { throw IOException("Unavailable system launcher") }
    requireTrustedPath(path.parent)
    requireTrustedPath(resolved)
    check(Files.isRegularFile(resolved, NOFOLLOW_LINKS) && Files.isExecutable(resolved)) { "Unavailable system launcher" }
}

private fun requireTrustedPath(path: Path) {
    var item: Path? = path
    while (item != null) {
        val uid = Files.getAttribute(item, "unix:uid") as Int
        val mode = Files.getAttribute(item, "unix:mode") as Int
        // No group/other write or setuid/setgid launchers.
        check(uid == 0 && mode and 0xC12 == 0) { "Untrusted system path: $item" }
        item = item.parent
    }
}

/** Bubblewrap binds recursively: don't let a preexisting unrelated host mount come along. */
private fun requireNoNestedMounts(roots: List<Path>) {
    Files.newBufferedReader(Path.of("/proc/self/mountinfo")).useLines { lines ->
        check(lines.none { line ->
            val encoded = line.split(' ', limit = 6)[4]
            val mount = Path.of(MOUNT_ESCAPE.replace(encoded) { it.groupValues[1].toInt(8).toChar().toString() })
            roots.any { root -> mount != root && mount.startsWith(root) }
        }) { "Command isolation would expose a nested host mount" }
    }
}

private val MOUNT_ESCAPE = Regex("\\\\([0-7]{3})")

/** Native classic BPF passed to bubblewrap. No sockets (including host pathname sockets or vsock),
 * no io_uring submission path, and no access to inherited Linux keyrings. Other ABIs fail closed. */
private fun workspaceSeccomp(): ByteArray {
    val (arch, blocked) = when (System.getProperty("os.arch")) {
        "amd64", "x86_64" -> 0xc000003e.toInt() to intArrayOf(41, 248, 249, 250, 425, 426, 427)
        "aarch64", "arm64" -> 0xc00000b7.toInt() to intArrayOf(198, 217, 218, 219, 425, 426, 427)
        else -> error("Workspace command isolation is unavailable on this architecture")
    }
    val code = ByteBuffer.allocate((7 + 2 * blocked.size) * 8).order(ByteOrder.nativeOrder())
    fun insn(op: Int, pass: Int, fail: Int, value: Int) {
        code.putShort(op.toShort()).put(pass.toByte()).put(fail.toByte()).putInt(value)
    }
    insn(0x20, 0, 0, 4) // load seccomp_data.arch
    insn(0x15, 1, 0, arch)
    insn(0x06, 0, 0, 0x80000000.toInt()) // kill the process on an incompatible syscall ABI
    insn(0x20, 0, 0, 0) // load seccomp_data.nr
    insn(0x45, 0, 1, 0x40000000) // reject x32 syscall numbers too
    insn(0x06, 0, 0, 0x80000000.toInt())
    for (syscall in blocked) {
        insn(0x15, 0, 1, syscall)
        insn(0x06, 0, 0, 0x00050001) // EPERM
    }
    insn(0x06, 0, 0, 0x7fff0000) // allow
    return code.array()
}

private class CommandOutput(private val limit: Int) {
    private val bytes = ByteArrayOutputStream(limit)
    private val buffer = ByteArray(8192)
    private var truncated = false

    fun drain(stream: InputStream) {
        // Give both streams, the deadline and cancellation a turn even under infinite output.
        repeat(16) {
            val available = stream.available()
            if (available <= 0) return
            val count = stream.read(buffer, 0, minOf(available, buffer.size))
            if (count <= 0) return
            val keep = minOf(count, limit - bytes.size())
            bytes.write(buffer, 0, keep)
            truncated = truncated || keep < count
        }
    }

    fun text(): String = bytes.toString(Charsets.UTF_8) + if (truncated) "\n[output truncated]" else ""
}
