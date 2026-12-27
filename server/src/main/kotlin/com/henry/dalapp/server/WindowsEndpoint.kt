package com.henry.dalapp.server

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Objects
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean

internal object WindowsEndpoint : ServerEndpoint {
    fun dataPath(home: Path = Path.of(System.getProperty("user.home"))): Path =
        home.resolve("AppData/Local/Dalapp/data")

    override fun phones(root: Path): PhoneListener = WindowsLan(root)

    override fun dataDirectory(): Path = privateDirectory(dataPath())

    override fun withLock(root: Path, serve: () -> Unit) {
        WindowsPaths.withDirectory(root) {
            val path = serverLock(root)
            val previousKey = if (Files.notExists(path, NOFOLLOW_LINKS)) null else {
                WindowsPaths.attributes(path).also { it.requireSingleFile() }.fileKey()
            }
            // Pin both the directory chain and the lock entry against rename for the entire store lifetime.
            FileChannel.open(path, CREATE, WRITE, NOFOLLOW_LINKS, NOSHARE_DELETE).use { file ->
                val opened = WindowsPaths.attributes(path)
                opened.requireSingleFile()
                if (previousKey != null && previousKey != opened.fileKey()) {
                    throw IOException("Dalapp server lock changed while opening")
                }
                if (file.size() != 0L) throw IOException("Dalapp server lock is not empty")
                val lock = try { file.tryLock() } catch (e: OverlappingFileLockException) {
                    throw IOException("Another server is already running", e)
                } ?: throw IOException("Another server is already running")
                lock.use {
                    serverPlatform.storage.restrictFile(path)
                    serve()
                }
            }
        }
    }

    /** Address only, not proof of server identity. A client verifies the owner SID on its connected
     * handle. The server assigns the local user role only on this restricted transport. */
    internal fun localPipeName(root: Path): String = WindowsPaths.withDirectory(root) {
        val identity = WindowsPaths.userSid + '\u0000' + root.toRealPath().toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray())
        "\\\\.\\pipe\\Dalapp-${HexFormat.of().formatHex(digest)}"
    }

    /** No request bytes before the connected object, not just its name, has been authenticated. */
    fun connect(root: Path): ServerConnection {
        val name = WString(localPipeName(root))
        // GENERIC_READ | READ_CONTROL | FILE_WRITE_DATA (not GENERIC_WRITE: it grants CREATE_PIPE_INSTANCE).
        // SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION prevents the peer from impersonating its caller.
        val flags = FILE_FLAG_OVERLAPPED or 0x00110000
        // A chat poll, upload and roster refresh may arrive during the same accept. Wait only
        // before opening a handle: once a request starts, its outcome must be reconciled by ID.
        val deadline = System.nanoTime() + MILLISECONDS.toNanos(2_000)
        var handle: Pointer
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Local connection interrupted")
            try {
                handle = checkedPipeHandle(pipeKernel.CreateFileW(name, 0x80020002.toInt(), 0, null, 3, flags, null), "open local Dalapp pipe")
                break
            } catch (e: PipeIOException) {
                if (e.code != ERROR_PIPE_BUSY || System.nanoTime() >= deadline) throw e
                if (pipeKernel.WaitNamedPipeW(name, 100) == 0 && Native.getLastError() != ERROR_SEM_TIMEOUT) throw e
            }
        }
        try {
            WindowsStorage.requirePrivatePipe(handle)
            return WindowsRpcPipe(handle)
        } catch (failure: Throwable) {
            closePipeHandle(handle)
            throw failure
        }
    }

    override fun prepareLocalListener(root: Path): ServerLocalBinding {
        check(Native.POINTER_SIZE == 8) { "Dalapp named pipes require a 64-bit process" }
        return WindowsRpcPipeBinding(WString(localPipeName(root)), WindowsPaths.userSid)
    }
}

private class WindowsRpcPipeBinding(private val address: WString, private val sid: String) : ServerLocalBinding {
    private val gate = Any()
    // Reserve synchronously at startup, including before any accepts. Never open or remove a pre-existing pipe.
    private var listener: WindowsRpcPipe? = newInstance(first = true)
    private var serving = false

    private fun newInstance(first: Boolean): WindowsRpcPipe {
        val descriptor = PointerByReference()
        // No Administrators, SYSTEM, Everyone or inherited ACE. Set owner explicitly (elevated tokens
        // can otherwise default to the Administrators group). Reject remote clients even with this SID.
        if (pipeSecurity.ConvertStringSecurityDescriptorToSecurityDescriptorW(
                WString("O:${sid}D:P(A;;GA;;;$sid)"), 1, descriptor, null,
            ) == 0) throw lastPipeError("create pipe security descriptor")
        val security = descriptor.value
        try {
            Memory(24).use { attributes -> // SECURITY_ATTRIBUTES: DWORD, padding, pointer, BOOL, padding.
                attributes.clear()
                attributes.setInt(0, attributes.size().toInt())
                attributes.setPointer(8, security)
                val handle = pipeKernel.CreateNamedPipeW(
                    address,
                    PIPE_ACCESS_DUPLEX or FILE_FLAG_OVERLAPPED or (if (first) FILE_FLAG_FIRST_PIPE_INSTANCE else 0),
                    PIPE_REJECT_REMOTE_CLIENTS, // byte type, byte read mode, wait mode (all zero).
                    PIPE_INSTANCE_LIMIT, PIPE_CHUNK, PIPE_CHUNK, 0, attributes,
                )
                return WindowsRpcPipe(checkedPipeHandle(handle, "create local Dalapp pipe"))
            }
        } finally {
            pipeKernel.LocalFree(security)
        }
    }

    override fun listen(serve: (() -> ServerConnection) -> Unit) {
        synchronized(gate) {
            check(!serving && listener != null) { "Dalapp pipe listener is not available" }
            serving = true
        }
        try { serve(::accept) } finally { close() }
    }

    private fun accept(): ServerConnection {
        while (true) {
            val current = synchronized(gate) { listener } ?: throw IOException("Dalapp pipe listener is closed")
            val connected = current.connect()
            synchronized(gate) {
                if (listener !== current) throw IOException("Dalapp pipe listener is closed")
                // Keep at least one instance alive across handoff (or an early client disconnect),
                // so another account cannot take over the name when the worker closes its handle.
                listener = newInstance(first = false)
            }
            if (connected) return current
            current.close()
        }
    }

    override fun close() {
        val current = synchronized(gate) { listener.also { listener = null } }
        current?.close()
    }
}

private class WindowsRpcPipe(initialHandle: Pointer) : ServerConnection {
    override val peer = HostPeer.LOCAL_WINDOWS_USER
    private val gate = Any()
    private val closing = AtomicBoolean()
    private var handle: Pointer? = initialHandle

    fun connect(): Boolean = try {
        transfer(0, "accept pipe", earlyConnect = true) { pipe, io -> pipeKernel.ConnectNamedPipe(pipe, io.overlapped) }
        true
    } catch (e: PipeIOException) {
        if (!e.peerGone) throw e
        false
    }

    override val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            Objects.checkFromIndexSize(offset, length, bytes.size)
            if (length == 0) return 0
            val chunk = minOf(length, PIPE_CHUNK)
            try {
                while (true) {
                    val read = transfer(chunk, "read pipe", copyRead = { io, count ->
                        io.buffer.read(0, bytes, offset, count)
                    }) { pipe, io -> pipeKernel.ReadFile(pipe, io.buffer, chunk, io.transferred, io.overlapped) }
                    // A zero-length peer write isn't EOF and InputStream can't return it as a read.
                    if (read != 0) return read
                }
            } catch (e: PipeIOException) {
                if (!e.peerGone) throw e
                return -1
            }
        }

        override fun close() = this@WindowsRpcPipe.close()
    }

    override val output: OutputStream = object : OutputStream() {
        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            Objects.checkFromIndexSize(offset, length, bytes.size)
            var sent = 0
            while (sent < length) {
                val chunk = minOf(length - sent, PIPE_CHUNK)
                val written = transfer(chunk, "write pipe") { pipe, io ->
                    io.buffer.write(0, bytes, offset + sent, chunk)
                    pipeKernel.WriteFile(pipe, io.buffer, chunk, io.transferred, io.overlapped)
                }
                if (written == 0) throw IOException("No progress writing Dalapp pipe")
                sent += written
            }
        }

        // Do not call FlushFileBuffers: it can block on an unresponsive reader. CloseHandle (without
        // DisconnectNamedPipe) leaves the successfully queued reply available to the Windows peer.
        override fun close() = this@WindowsRpcPipe.close()
    }

    private fun interruptCheck() {
        if (closing.get()) throw IOException("Dalapp pipe is closed")
        // Main uses runInterruptible, which translates InterruptedException into coroutine cancellation.
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Dalapp pipe I/O interrupted")
    }

    private fun transfer(
        capacity: Int,
        action: String,
        earlyConnect: Boolean = false,
        copyRead: ((PipeIo, Int) -> Unit)? = null,
        issue: (Pointer, PipeIo) -> Int,
    ): Int = synchronized(gate) {
        interruptCheck()
        val pipe = handle ?: throw IOException("Dalapp pipe is closed")
        val io = PipeIo(capacity)
        var pending = false
        try {
            // Even an immediate ReadFile/WriteFile success uses the OVERLAPPED result for its count.
            val count = if (issue(pipe, io) != 0) {
                if (earlyConnect) 0 else io.result(pipe)
            } else when (val code = Native.getLastError()) {
                ERROR_PIPE_CONNECTED -> if (earlyConnect) 0 else throw PipeIOException(action, code)
                ERROR_IO_PENDING -> {
                    pending = true
                    io.await(pipe, ::interruptCheck).also { pending = false }
                }
                else -> throw PipeIOException(action, code)
            }
            if (count < 0) throw PipeIOException(action, -count)
            if (count > capacity) throw IOException("Invalid byte count from Dalapp pipe")
            copyRead?.invoke(io, count)
            count
        } catch (failure: Throwable) {
            if (pending) {
                // The native operation still owns its memory. Retire this connection and hand the
                // handle/event/buffers to the reaper; Main's timeout must not wait for native completion.
                handle = null
                if (pipeKernel.CancelIoEx(pipe, io.overlapped) == 0) {
                    val code = Native.getLastError()
                    if (code != ERROR_NOT_FOUND) failure.addSuppressed(PipeIOException("cancel pipe I/O", code))
                }
                try { reapPipe(pipe, io) } catch (cleanup: IOException) { failure.addSuppressed(cleanup) }
            }
            throw failure
        } finally {
            if (!pending) io.close()
        }
    }

    override fun close() {
        closing.set(true)
        synchronized(gate) {
            val pipe = handle ?: return
            handle = null
            closePipeHandle(pipe)
        }
    }
}

/** 64-bit OVERLAPPED, followed by a DWORD transfer count and the native buffer; all survive pending I/O. */
private class PipeIo(capacity: Int) : AutoCloseable {
    val overlapped = Memory(40L + capacity)
    val transferred: Pointer = overlapped.share(32)
    val buffer: Pointer get() = overlapped.share(40)
    private val event: Pointer

    init {
        overlapped.clear()
        try {
            event = checkedPipeHandle(pipeKernel.CreateEventW(null, 1, 0, null), "create pipe I/O event")
            overlapped.setPointer(24, event)
        } catch (failure: Throwable) {
            overlapped.close()
            throw failure
        }
    }

    fun count(): Int = transferred.getInt(0)

    fun result(pipe: Pointer): Int = if (pipeKernel.GetOverlappedResult(pipe, overlapped, transferred, 0) != 0) {
        count()
    } else -Native.getLastError()

    fun await(pipe: Pointer, checkCancelled: () -> Unit): Int {
        while (true) {
            checkCancelled()
            when (val wait = pipeKernel.WaitForSingleObject(event, INTERRUPT_POLL_MS)) {
                WAIT_OBJECT_0 -> {
                    val result = result(pipe)
                    if (result != -ERROR_IO_INCOMPLETE) return result
                }
                WAIT_TIMEOUT -> Unit
                WAIT_FAILED -> throw lastPipeError("wait for pipe I/O")
                else -> throw IOException("Unexpected pipe wait result ($wait)")
            }
        }
    }

    override fun close() {
        try { closePipeHandle(event) } finally { overlapped.use { it.clear() } }
    }
}

private val pipeReaper by lazy {
    Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "dalapp-pipe-reaper").apply { isDaemon = true } }
}

private fun reapPipe(pipe: Pointer, io: PipeIo) {
    if (io.result(pipe) == -ERROR_IO_INCOMPLETE) {
        pipeReaper.schedule(Runnable { reapPipe(pipe, io) }, INTERRUPT_POLL_MS.toLong(), MILLISECONDS)
    } else {
        io.use { closePipeHandle(pipe) }
    }
}

private fun checkedPipeHandle(handle: Pointer?, action: String): Pointer =
    handle?.takeUnless { Pointer.nativeValue(it) == -1L } ?: throw lastPipeError(action)

private fun closePipeHandle(handle: Pointer) {
    if (pipeKernel.CloseHandle(handle) == 0) throw lastPipeError("close pipe handle")
}

private fun lastPipeError(action: String) = PipeIOException(action, Native.getLastError())

private class PipeIOException(action: String, val code: Int) : IOException("Win32 could not $action ($code)") {
    val peerGone: Boolean get() = code == ERROR_BROKEN_PIPE || code == ERROR_NO_DATA || code == ERROR_PIPE_NOT_CONNECTED
}

private const val PIPE_ACCESS_DUPLEX = 0x00000003
private const val PIPE_REJECT_REMOTE_CLIENTS = 0x00000008
private const val FILE_FLAG_FIRST_PIPE_INSTANCE = 0x00080000
private const val FILE_FLAG_OVERLAPPED = 0x40000000
private const val PIPE_CHUNK = 8192
private const val PIPE_INSTANCE_LIMIT = 254 // Finite native limit, including clients retaining closed instances.
private const val INTERRUPT_POLL_MS = 25
private const val WAIT_OBJECT_0 = 0
private const val WAIT_TIMEOUT = 258
private const val WAIT_FAILED = -1
private const val ERROR_BROKEN_PIPE = 109
private const val ERROR_SEM_TIMEOUT = 121
private const val ERROR_PIPE_BUSY = 231
private const val ERROR_NO_DATA = 232
private const val ERROR_PIPE_NOT_CONNECTED = 233
private const val ERROR_PIPE_CONNECTED = 535
private const val ERROR_IO_INCOMPLETE = 996
private const val ERROR_IO_PENDING = 997
private const val ERROR_NOT_FOUND = 1168

private val pipeKernel by lazy { Native.load("kernel32", DalappPipeKernel::class.java) }
private val pipeSecurity by lazy { Native.load("advapi32", DalappPipeSecurity::class.java) }

internal interface DalappPipeKernel : StdCallLibrary {
    fun CreateFileW(name: WString, access: Int, share: Int, attributes: Pointer?, open: Int, flags: Int, template: Pointer?): Pointer?
    fun CreateNamedPipeW(name: WString, open: Int, mode: Int, instances: Int, outSize: Int, inSize: Int,
                         timeout: Int, attributes: Pointer): Pointer?
    fun WaitNamedPipeW(name: WString, timeout: Int): Int
    fun ConnectNamedPipe(pipe: Pointer, overlapped: Pointer): Int
    fun ReadFile(pipe: Pointer, bytes: Pointer, size: Int, read: Pointer, overlapped: Pointer): Int
    fun WriteFile(pipe: Pointer, bytes: Pointer, size: Int, written: Pointer, overlapped: Pointer): Int
    fun CreateEventW(attributes: Pointer?, manualReset: Int, initialState: Int, name: WString?): Pointer?
    fun WaitForSingleObject(handle: Pointer, timeout: Int): Int
    fun GetOverlappedResult(pipe: Pointer, overlapped: Pointer, transferred: Pointer, wait: Int): Int
    fun CancelIoEx(pipe: Pointer, overlapped: Pointer): Int
    fun CloseHandle(handle: Pointer): Int
    fun LocalFree(memory: Pointer): Pointer?
}

internal interface DalappPipeSecurity : StdCallLibrary {
    fun ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl: WString, revision: Int,
                                                             descriptor: PointerByReference, size: Pointer?): Int
}
