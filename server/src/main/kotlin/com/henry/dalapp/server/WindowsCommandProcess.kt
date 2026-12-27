package com.henry.dalapp.server

import com.henry.dalapp.env.CommandCapture
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Kept as a Process so the normal command collector owns streaming and receipts. */
internal class WindowsCommandProcess private constructor(
    private val job: Pointer,
    private val process: Pointer,
    private val thread: Pointer,
    private val processId: Long,
    private val stdout: WindowsPipe,
    private val stderr: WindowsPipe,
    private val capture: CommandCapture,
) : Process(), Closeable {
    private var stopAttempted = false
    private val stdin = OutputStream.nullOutputStream()

    fun resume() {
        if (kernel.ResumeThread(thread) != 1) throw windowsFailure("ResumeThread")
    }

    override fun pid() = processId
    override fun getOutputStream() = stdin
    override fun getInputStream(): InputStream = stdout
    override fun getErrorStream(): InputStream = stderr
    override fun isAlive() = !waitFor(0, TimeUnit.MILLISECONDS)
    override fun waitFor(): Int {
        if (kernel.WaitForSingleObject(process, -1) != WAIT_OBJECT_0) throw windowsFailure("WaitForSingleObject")
        return exitValue()
    }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = when (
        kernel.WaitForSingleObject(process, unit.toMillis(timeout).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
    ) {
        WAIT_OBJECT_0 -> true
        WAIT_TIMEOUT -> false
        else -> throw windowsFailure("WaitForSingleObject")
    }
    override fun exitValue(): Int {
        if (isAlive) throw IllegalThreadStateException("PowerShell is still running")
        val exitCode = IntByReference()
        requireWin(kernel.GetExitCodeProcess(process, exitCode), "GetExitCodeProcess")
        return exitCode.value
    }
    override fun destroy() = stopTree()

    fun stopTree() {
        if (stopAttempted) return
        stopAttempted = true
        var confirmed = false
        try { confirmed = stopJob(job) } finally {
            if (!confirmed) capture.markStopUnconfirmed()
        }
    }

    override fun close() {
        try { stopTree() } finally {
            // This last non-inherited handle kills the job even if verification failed above.
            closeHandle(job)
            stdout.close()
            stderr.close()
            closeHandle(thread)
            closeHandle(process)
        }
    }

    companion object {
        /** createInDirectory holds and rechecks the directory only across CreateProcessW. */
        fun launch(
            directory: Path,
            arguments: String,
            script: String,
            /** A project's tool folders, first on PATH; empty for the assistant's own workspace. */
            toolDirs: List<Path>,
            capture: CommandCapture,
            createInDirectory: (() -> Unit) -> Unit,
        ): WindowsCommandProcess {
            check(Native.POINTER_SIZE == 8) { "PowerShell launch requires 64-bit Windows" }
            val system = windowsDirectory(kernel::GetSystemDirectoryW)
            val windows = windowsDirectory(kernel::GetWindowsDirectoryW)
            val executable = system.resolve("WindowsPowerShell/v1.0/powershell.exe")
            val commandLine = "\"$executable\" $arguments"
            val job = handle(kernel.CreateJobObjectW(null, null), "CreateJobObjectW")
            var input: Pointer? = null
            var output: PipeHandles? = null
            var error: PipeHandles? = null
            var process: Pointer? = null
            var thread: Pointer? = null
            var transferred = false
            try {
                // JOBOBJECT_EXTENDED_LIMIT_INFORMATION (Win64); LimitFlags in its basic limits at offset 16.
                Memory(144).use { limits ->
                    limits.clear()
                    limits.setInt(16, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE)
                    requireWin(kernel.SetInformationJobObject(job, 9, limits, 144), "SetInformationJobObject")
                }
                Memory(24).use { inheritable -> // SECURITY_ATTRIBUTES (Win64)
                    inheritable.clear()
                    inheritable.setInt(0, 24)
                    inheritable.setInt(16, 1)
                    val stdin = handle(kernel.CreateFileW(WString("NUL"), Int.MIN_VALUE, 3, inheritable, 3, 0, null), "Open NUL")
                    input = stdin
                    val stdout = pipe().also { output = it }
                    val stderr = pipe().also { error = it }
                    withAttributes(job, stdin, stdout.write, stderr.write) { attributes ->
                        // STARTUPINFOEXW + PROCESS_INFORMATION (Win64).
                        Memory(112).use { startup -> Memory(24).use { result ->
                            startup.clear()
                            startup.setInt(0, 112)
                            // Windows PowerShell 5.1 uses .NET Framework's OutputEncoding setter,
                            // which requires a console. A new hidden console keeps its code page local.
                            startup.setInt(60, STARTF_USESTDHANDLES or STARTF_USESHOWWINDOW)
                            startup.setShort(64, 0) // SW_HIDE
                            startup.setPointer(80, stdin)
                            startup.setPointer(88, stdout.write)
                            startup.setPointer(96, stderr.write)
                            startup.setPointer(104, attributes)
                            Memory(2L * (commandLine.length + 1)).use { line ->
                                line.setWideString(0, commandLine)
                                val bytes = windowsEnvironmentBlock(system, windows, script, toolDirs)
                                Memory(bytes.size.toLong()).use { environment ->
                                    environment.write(0, bytes, 0, bytes.size)
                                    createInDirectory {
                                        requireWin(kernel.CreateProcessW(WString(executable.toString()), line, null, null, 1,
                                            CREATE_SUSPENDED or CREATE_NEW_CONSOLE or CREATE_UNICODE_ENVIRONMENT or EXTENDED_STARTUPINFO_PRESENT,
                                            environment, WString(directory.toString()), startup, result), "CreateProcessW in command job")
                                        // Track even if releasing the directory locks throws. The thread is still suspended.
                                        process = result.getPointer(0)
                                        thread = result.getPointer(8)
                                    }
                                }
                            }
                            WindowsCommandProcess(job, checkNotNull(process), checkNotNull(thread),
                                result.getInt(16).toUInt().toLong(), WindowsPipe(stdout.read), WindowsPipe(stderr.read), capture)
                        } }
                    }.also { transferred = true }
                }.let { return it }
            } finally {
                closeHandle(input)
                closeHandle(output?.write)
                closeHandle(error?.write)
                if (!transferred) {
                    try {
                        if (process != null && !stopJob(job)) capture.markStopUnconfirmed()
                    } finally {
                        closeHandle(thread)
                        closeHandle(process)
                        closeHandle(output?.read)
                        closeHandle(error?.read)
                        closeHandle(job)
                    }
                }
            }
        }
    }
}

private const val WAIT_OBJECT_0 = 0
private const val WAIT_TIMEOUT = 258
private const val ERROR_BROKEN_PIPE = 109
private const val STARTF_USESHOWWINDOW = 0x1
private const val STARTF_USESTDHANDLES = 0x100
private const val CREATE_SUSPENDED = 0x4
private const val CREATE_NEW_CONSOLE = 0x10
private const val CREATE_UNICODE_ENVIRONMENT = 0x400
private const val EXTENDED_STARTUPINFO_PRESENT = 0x00080000
private const val JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000
private const val PROC_THREAD_ATTRIBUTE_HANDLE_LIST = 0x00020002L
private const val PROC_THREAD_ATTRIBUTE_JOB_LIST = 0x0002000DL
private val windowsShellLog = Logger.getLogger("DalappWindowsShell")
private val kernel by lazy { Native.load("kernel32", WindowsCommandKernel::class.java) }

private fun <T> withAttributes(job: Pointer, stdin: Pointer, stdout: Pointer, stderr: Pointer, block: (Pointer) -> T): T {
    val size = LongByReference()
    kernel.InitializeProcThreadAttributeList(null, 2, 0, size)
    if (size.value <= 0) throw windowsFailure("Size process attributes")
    return Memory(size.value).use { attributes ->
        requireWin(kernel.InitializeProcThreadAttributeList(attributes, 2, 0, size), "InitializeProcThreadAttributeList")
        Memory(24).use { handles -> Memory(8).use { jobs ->
            try {
                handles.setPointer(0, stdin)
                handles.setPointer(8, stdout)
                handles.setPointer(16, stderr)
                jobs.setPointer(0, job)
                requireWin(kernel.UpdateProcThreadAttribute(attributes, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, handles, 24, null, null),
                    "Restrict inherited command handles")
                // Windows 10 / Server 2016+: create already assigned or fail. There is no unbound runnable process.
                requireWin(kernel.UpdateProcThreadAttribute(attributes, 0, PROC_THREAD_ATTRIBUTE_JOB_LIST, jobs, 8, null, null),
                    "Bind command job at creation")
                block(attributes)
            } finally {
                kernel.DeleteProcThreadAttributeList(attributes)
            }
        } }
    }
}

private fun stopJob(job: Pointer): Boolean {
    var interrupted = Thread.interrupted()
    try {
        // JOBOBJECT_BASIC_ACCOUNTING_INFORMATION (Win64); ActiveProcesses at offset 40.
        Memory(48).use { counts ->
            fun empty() = kernel.QueryInformationJobObject(job, 1, counts, 48, null) != 0 && counts.getInt(40) == 0
            if (empty()) return true
            val terminated = kernel.TerminateJobObject(job, 1)
            if (terminated == 0) windowsShellLog.warning(windowsFailure("TerminateJobObject").message)
            val start = System.nanoTime()
            do {
                if (empty()) return true
                try { Thread.sleep(10) } catch (_: InterruptedException) { interrupted = true }
            } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2))
        }
        windowsShellLog.warning("Cannot confirm Windows command job is empty")
        return false
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

private data class PipeHandles(val read: Pointer, val write: Pointer)

private fun pipe(): PipeHandles {
    val read = PointerByReference()
    val write = PointerByReference()
    requireWin(kernel.CreatePipe(read, write, null, 0), "CreatePipe")
    val handles = PipeHandles(read.value, write.value)
    try {
        requireWin(kernel.SetHandleInformation(handles.write, 1, 1), "Allow command writer inheritance")
        return handles
    } catch (failure: Throwable) {
        closeHandle(handles.read)
        closeHandle(handles.write)
        throw failure
    }
}

private class WindowsPipe(private var handle: Pointer?) : InputStream() {
    private val count = IntByReference()
    override fun available(): Int {
        val current = handle ?: return 0
        if (kernel.PeekNamedPipe(current, null, 0, null, count, null) != 0) return count.value
        val failure = Native.getLastError()
        if (failure == ERROR_BROKEN_PIPE) return 0
        throw windowsFailure("PeekNamedPipe", failure)
    }
    override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        java.util.Objects.checkFromIndexSize(offset, length, bytes.size)
        if (length == 0) return 0
        val current = handle ?: return -1
        val buffer = if (offset == 0) bytes else ByteArray(length)
        if (kernel.ReadFile(current, buffer, length, count, null) == 0) {
            val failure = Native.getLastError()
            if (failure == ERROR_BROKEN_PIPE) return -1
            throw windowsFailure("ReadFile", failure)
        }
        if (count.value == 0) return -1
        if (offset != 0) buffer.copyInto(bytes, offset, 0, count.value)
        return count.value
    }
    override fun close() {
        val current = handle
        handle = null
        closeHandle(current)
    }
}

private fun windowsDirectory(read: (CharArray, Int) -> Int): Path {
    val buffer = CharArray(260)
    val length = read(buffer, buffer.size)
    if (length <= 0 || length >= buffer.size) throw windowsFailure("Read Windows system directory")
    return Path.of(String(buffer, 0, length)).also { check(it.isAbsolute) }
}

private fun windowsEnvironmentBlock(system: Path, windows: Path, script: String, toolDirs: List<Path>): ByteArray =
    windowsEnvironment(system, windows, script, toolDirs, commandJavaHome(toolDirs, "java.exe"), System::getenv)
        .entries.joinToString("\u0000", postfix = "\u0000\u0000") { "${it.key}=${it.value}" }.toByteArray(Charsets.UTF_16LE)

/** Pure: [inherited] reads the daemon's environment, [javaHome] comes from the project's tool folders. */
internal fun windowsEnvironment(
    system: Path,
    windows: Path,
    script: String,
    toolDirs: List<Path>,
    javaHome: Path?,
    inherited: (String) -> String?,
): Map<String, String> {
    val env = java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
    // Allow only Windows account locations from the daemon environment. No daemon secrets, user PATH or modules.
    for (name in listOf("USERPROFILE", "LOCALAPPDATA", "APPDATA", "ProgramData", "ProgramFiles", "ProgramW6432", "TEMP", "TMP")) {
        inherited(name)?.takeIf { runCatching { Path.of(it).isAbsolute }.getOrDefault(false) }?.let { env[name] = it }
    }
    val powershell = system.resolve("WindowsPowerShell/v1.0")
    env["SystemRoot"] = windows.toString()
    env["windir"] = windows.toString()
    env["SystemDrive"] = windows.root.toString().trimEnd('\\')
    env["ComSpec"] = system.resolve("cmd.exe").toString()
    env["PATH"] = commandSearchPath(toolDirs, listOf(system, windows, powershell).map(Path::toString), ';')
    env["PATHEXT"] = ".COM;.EXE;.BAT;.CMD"
    env["PSModulePath"] = powershell.resolve("Modules").toString()
    env["PYTHONUTF8"] = "1"
    // A JVM writing to a pipe encodes with the system ANSI code page (GBK on Chinese Windows); the receipt reads UTF-8.
    env["JAVA_TOOL_OPTIONS"] = "-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8"
    javaHome?.let { env["JAVA_HOME"] = it.toString() }
    env["DALAPP_COMMAND"] = script
    return env
}

private fun requireWin(value: Int, operation: String) {
    if (value == 0) throw windowsFailure(operation)
}
private fun handle(value: Pointer?, operation: String): Pointer =
    value?.takeUnless { Pointer.nativeValue(it) == -1L } ?: throw windowsFailure(operation)
private fun closeHandle(handle: Pointer?) {
    if (handle != null && kernel.CloseHandle(handle) == 0) windowsShellLog.warning(windowsFailure("CloseHandle").message)
}
private fun windowsFailure(operation: String, code: Int = Native.getLastError()) = IOException("$operation failed (Windows error $code)")

// Kernel32 only; pointers represent Win64 HANDLEs and SIZE_T/ULONG_PTR arguments are Long.
internal interface WindowsCommandKernel : StdCallLibrary {
    fun GetSystemDirectoryW(buffer: CharArray, count: Int): Int
    fun GetWindowsDirectoryW(buffer: CharArray, count: Int): Int
    fun CreateFileW(path: WString, access: Int, share: Int, security: Pointer?, creation: Int, flags: Int, template: Pointer?): Pointer?
    fun CreateJobObjectW(security: Pointer?, name: WString?): Pointer?
    fun SetInformationJobObject(job: Pointer, information: Int, data: Pointer, length: Int): Int
    fun QueryInformationJobObject(job: Pointer, information: Int, data: Pointer, length: Int, returned: IntByReference?): Int
    fun TerminateJobObject(job: Pointer, exitCode: Int): Int
    fun InitializeProcThreadAttributeList(list: Pointer?, count: Int, flags: Int, size: LongByReference): Int
    fun UpdateProcThreadAttribute(list: Pointer, flags: Int, key: Long, value: Pointer, size: Long, previous: Pointer?, returned: Pointer?): Int
    fun DeleteProcThreadAttributeList(list: Pointer)
    fun CreateProcessW(application: WString, command: Pointer, processAttributes: Pointer?, threadAttributes: Pointer?,
        inheritHandles: Int, flags: Int, environment: Pointer, directory: WString, startup: Pointer, information: Pointer): Int
    fun ResumeThread(thread: Pointer): Int
    fun WaitForSingleObject(handle: Pointer, milliseconds: Int): Int
    fun GetExitCodeProcess(process: Pointer, exitCode: IntByReference): Int
    fun CloseHandle(handle: Pointer): Int
    fun CreatePipe(read: PointerByReference, write: PointerByReference, security: Pointer?, size: Int): Int
    fun SetHandleInformation(handle: Pointer, mask: Int, flags: Int): Int
    fun PeekNamedPipe(handle: Pointer, buffer: Pointer?, size: Int, read: IntByReference?, available: IntByReference, left: IntByReference?): Int
    fun ReadFile(handle: Pointer, buffer: ByteArray, length: Int, read: IntByReference, overlapped: Pointer?): Int
}
