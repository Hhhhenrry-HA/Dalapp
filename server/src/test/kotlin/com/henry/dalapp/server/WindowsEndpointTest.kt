package com.henry.dalapp.server

import com.henry.dalapp.env.readDalappFrame
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean

class WindowsEndpointTest {
    @get:Rule val folder = TemporaryFolder()

    private val clientApi by lazy { Native.load("kernel32", WindowsEndpointTestKernel::class.java) }
    private val securityApi by lazy { Native.load("advapi32", WindowsEndpointTestSecurity::class.java) }

    @Test(timeout = 15_000L) fun `ready binding refuses another first instance and releases name at shutdown`() {
        val root = temporaryRoot()
        val name = WindowsEndpoint.localPipeName(root)
        WindowsEndpoint.prepareLocalListener(root).use {
            // Same SID as the server: the ACL alone wouldn't prevent another instance.
            assertThrows(IOException::class.java) { WindowsEndpoint.prepareLocalListener(root).close() }
            withClient(name) { client -> assertOwnerOnly(client) }
        }
        WindowsEndpoint.prepareLocalListener(root).use { binding ->
            binding.listen { accept ->
                withClient(name) { client ->
                    accept().use { it.output.write(0xfa) }
                    // Read after server handle closes; no unusable or truncated reply from cleanup.
                    assertArrayEquals(byteArrayOf(0xfa.toByte()), readClient(client, 1))
                }
            }
        }
    }

    @Test(timeout = 15_000L) fun `parallel local clients wait for new pipe instances without repeating their frames`() {
        val root = temporaryRoot()
        WindowsEndpoint.prepareLocalListener(root).use { binding ->
            binding.listen { accept ->
                val clients = (1..6).map { id ->
                    FutureTask {
                        WindowsEndpoint.connect(root).use { client ->
                            client.output.write("$id\n".encodeToByteArray())
                            checkNotNull(readDalappFrame(client.input, 128)).toString(Charsets.UTF_8)
                        }
                    }.also { Thread(it, "dalapp-pipe-client-$id").apply { isDaemon = true; start() } }
                }
                val received = mutableSetOf<String>()
                repeat(clients.size) {
                    accept().use { request ->
                        val id = checkNotNull(readDalappFrame(request.input, 128)).toString(Charsets.UTF_8)
                        assertTrue(received.add(id))
                        request.output.write("$id\n".encodeToByteArray())
                    }
                }
                clients.forEachIndexed { index, task -> assertEquals((index + 1).toString(), task.get(3, SECONDS)) }
            }
        }
    }

    @Test(timeout = 15_000L) fun `partially sent frame never becomes a request and next connection works`() {
        val root = temporaryRoot()
        val name = WindowsEndpoint.localPipeName(root)
        WindowsEndpoint.prepareLocalListener(root).use { binding ->
            binding.listen { accept ->
                // Disconnect before accept: the abandoned instance must not poison the listener.
                withClient(name) {}
                val accepted = CountDownLatch(1)
                val read = FutureTask {
                    accept().use { request ->
                        accepted.countDown()
                        readDalappFrame(request.input, 128)
                    }
                }
                Thread(read, "dalapp-pipe-test").apply { isDaemon = true; start() }
                withClient(name, wait = true) { client ->
                    writeClient(client, "incomplete")
                    assertTrue(accepted.await(3, SECONDS))
                }
                assertNull(read.get(3, SECONDS))
                assertRoundTrip(name, accept)
            }
        }
    }

    @Test(timeout = 15_000L) fun `gateway timeout interrupts a pending read without waiting for the peer`() {
        withListener { name, accept ->
            withClient(name) {
                accept().use { connection ->
                    assertTimesOut { connection.input.read() }
                    assertThrows(IOException::class.java) { connection.output.write(1) }
                }
            }
            assertRoundTrip(name, accept)
        }
    }

    @Test(timeout = 15_000L) fun `gateway timeout interrupts a pending write when client never reads`() {
        withListener { name, accept ->
            withClient(name) {
                accept().use { connection ->
                    val response = ByteArray(4 * 1024 * 1024) { 0x42 }
                    assertTimesOut { connection.output.write(response) }
                }
            }
            assertRoundTrip(name, accept)
        }
    }

    @Test(timeout = 15_000L) fun `write to disconnected peer fails without breaking next connection`() {
        withListener { name, accept ->
            val peer = withClient(name) { accept() }
            peer.use { assertThrows(IOException::class.java) { it.output.write(0x42) } }
            assertRoundTrip(name, accept)
        }
    }

    @Test(timeout = 15_000L) fun `lock refuses a second writer and never deletes a nonempty lock`() {
        val root = temporaryRoot()
        val lock = root.resolve("server.lock")
        WindowsEndpoint.withLock(root) {
            assertThrows(IOException::class.java) { WindowsEndpoint.withLock(root) { error("Second writer admitted") } }
            assertNativeLockHeld(lock)
        }
        WindowsEndpoint.withLock(root) {}
        Files.writeString(lock, "unrelated")
        assertThrows(IllegalStateException::class.java) { WindowsEndpoint.withLock(root) { error("Invalid lock admitted") } }
        assertEquals("unrelated", Files.readString(lock))
    }

    @Test(timeout = 15_000L) fun `hard linked lock file is rejected and left intact`() {
        val root = temporaryRoot()
        val original = Files.createFile(root.resolve("another-file"))
        val lock = Files.createLink(root.resolve("server.lock"), original)
        assertThrows(IOException::class.java) { WindowsEndpoint.withLock(root) { error("Hard-linked lock admitted") } }
        assertTrue(Files.isSameFile(original, lock))
    }

    @Test fun `directory and read handles deny rename and writes only while pinned`() {
        val root = temporaryRoot()
        val parent = Files.createDirectory(root.resolve("parent"))
        val nested = Files.createDirectory(parent.resolve("sub"))
        val file = Files.writeString(nested.resolve("input"), "original")
        val moved = root.resolve("moved")
        WindowsPaths.withDirectory(nested) {
            assertThrows(IOException::class.java) { Files.move(parent, moved) }
            assertThrows(IOException::class.java) { Files.move(nested, moved) }
            WindowsWorkspaceAccess.withFile(file) {
                assertThrows(IOException::class.java) { Files.writeString(file, "changed") }
                assertThrows(IOException::class.java) { Files.move(file, moved) }
                assertEquals("original", Files.readString(file))
            }
            Files.writeString(file, "updated")
        }
        Files.move(parent, moved)
        assertEquals("updated", Files.readString(moved.resolve("sub/input")))
    }

    private fun assertNativeLockHeld(lock: Path) {
        val handle = clientApi.CreateFileW(WString(lock.toString()), 0x40000000, 3, null, 3, 0, null)
        check(handle != null && Pointer.nativeValue(handle) != -1L) { "Could not open second lock handle" }
        try {
            Memory(32).use { overlapped ->
                overlapped.clear()
                // LOCKFILE_FAIL_IMMEDIATELY | LOCKFILE_EXCLUSIVE_LOCK, byte at offset 0.
                val locked = clientApi.LockFileEx(handle, 3, 0, 1, 0, overlapped)
                val code = Native.getLastError()
                assertEquals(0, locked)
                assertEquals(33, code) // ERROR_LOCK_VIOLATION
            }
        } finally { assertTrue(clientApi.CloseHandle(handle) != 0) }
    }

    private fun temporaryRoot(): Path {
        assumeTrue(System.getProperty("os.name").startsWith("Windows") && Native.POINTER_SIZE == 8)
        return privateDirectory(folder.root.toPath().toRealPath().resolve("data"))
    }

    private fun withListener(test: (String, () -> ServerConnection) -> Unit) {
        val root = temporaryRoot()
        val name = WindowsEndpoint.localPipeName(root)
        WindowsEndpoint.prepareLocalListener(root).use { binding -> binding.listen { accept -> test(name, accept) } }
    }

    private fun assertRoundTrip(name: String, accept: () -> ServerConnection) {
        withClient(name) { client ->
            writeClient(client, "request\n")
            accept().use { connection ->
                assertEquals(HostPeer.LOCAL_WINDOWS_USER, connection.peer)
                val frame = readDalappFrame(connection.input, 128)
                assertArrayEquals("request".encodeToByteArray(), checkNotNull(frame).toByteArray())
                connection.output.write("reply\n".encodeToByteArray())
                connection.output.flush()
            }
            assertArrayEquals("reply\n".encodeToByteArray(), readClient(client, 6))
        }
    }

    private fun assertTimesOut(operation: () -> Unit) = runBlocking {
        val started = AtomicBoolean()
        assertNull(withTimeoutOrNull(800) {
            runInterruptible(Dispatchers.IO) {
                started.set(true)
                operation()
            }
            true
        })
        assertTrue("The I/O must start before the timeout", started.get())
    }

    private fun <T> withClient(name: String, wait: Boolean = false, block: (Pointer) -> T): T {
        val address = WString(name)
        if (wait) assertTrue(clientApi.WaitNamedPipeW(address, 3_000) != 0)
        // GENERIC_READ (also used for PeekNamedPipe), READ_CONTROL and FILE_WRITE_DATA, not
        // GENERIC_WRITE, which includes FILE_CREATE_PIPE_INSTANCE. Restrict impersonation to identification.
        val handle = clientApi.CreateFileW(address, 0x80020002.toInt(), 0, null, 3, 0x00110000, null)
        if (handle == null || Pointer.nativeValue(handle) == -1L) {
            throw IOException("Open test named pipe failed (${Native.getLastError()})")
        }
        try { return block(handle) } finally { assertTrue(clientApi.CloseHandle(handle) != 0) }
    }

    private fun writeClient(handle: Pointer, text: String) {
        val bytes = text.encodeToByteArray()
        Memory(bytes.size.toLong()).use { data ->
            Memory(4).use { count ->
                data.write(0, bytes, 0, bytes.size)
                assertTrue(clientApi.WriteFile(handle, data, bytes.size, count, null) != 0)
                assertEquals(bytes.size, count.getInt(0))
            }
        }
    }

    private fun readClient(handle: Pointer, expected: Int): ByteArray = Memory(expected.toLong()).use { data ->
        Memory(4).use { count ->
            val deadline = System.nanoTime() + SECONDS.toNanos(3)
            var offset = 0
            while (offset < expected) {
                assertTrue("No complete reply before deadline", System.nanoTime() < deadline)
                assertTrue("Pipe broke before complete reply", clientApi.PeekNamedPipe(handle, null, 0, null, count, null) != 0)
                val available = count.getInt(0)
                if (available == 0) {
                    Thread.sleep(5)
                    continue
                }
                val size = minOf(expected - offset, available)
                assertTrue(clientApi.ReadFile(handle, data.share(offset.toLong()), size, count, null) != 0)
                offset += count.getInt(0)
            }
            data.getByteArray(0, expected)
        }
    }

    private fun assertOwnerOnly(handle: Pointer) {
        val owner = PointerByReference()
        val dacl = PointerByReference()
        val descriptor = PointerByReference()
        // SE_KERNEL_OBJECT; OWNER_SECURITY_INFORMATION | DACL_SECURITY_INFORMATION.
        assertEquals(0, securityApi.GetSecurityInfo(handle, 6, 5, owner, null, dacl, null, descriptor))
        try {
            val sid = PointerByReference()
            assertTrue(securityApi.ConvertSidToStringSidW(owner.value, sid) != 0)
            try { assertEquals(WindowsPaths.userSid, sid.value.getWideString(0)) }
            finally { clientApi.LocalFree(sid.value) }
            val acl = checkNotNull(dacl.value)
            assertEquals(1, acl.getShort(4).toInt()) // ACL.AceCount
            val entry = PointerByReference()
            assertTrue(securityApi.GetAce(acl, 0, entry) != 0)
            assertEquals(0, entry.value.getByte(0).toInt()) // ACCESS_ALLOWED_ACE
            assertEquals(0, entry.value.getByte(1).toInt()) // not inherited
            assertTrue(securityApi.EqualSid(owner.value, entry.value.share(8)) != 0)
        } finally {
            clientApi.LocalFree(descriptor.value)
        }
    }
}

internal interface WindowsEndpointTestKernel : StdCallLibrary {
    fun CreateFileW(name: WString, access: Int, share: Int, attributes: Pointer?, open: Int, flags: Int,
                    template: Pointer?): Pointer?
    fun CloseHandle(handle: Pointer): Int
    fun LocalFree(memory: Pointer): Pointer?
    fun WaitNamedPipeW(name: WString, timeout: Int): Int
    fun LockFileEx(handle: Pointer, flags: Int, reserved: Int, bytesLow: Int, bytesHigh: Int, overlapped: Pointer): Int
    fun ReadFile(handle: Pointer, dest: Pointer, count: Int, read: Pointer, overlapped: Pointer?): Int
    fun WriteFile(handle: Pointer, src: Pointer, count: Int, written: Pointer, overlapped: Pointer?): Int
    fun PeekNamedPipe(handle: Pointer, data: Pointer?, size: Int, read: Pointer?, available: Pointer, left: Pointer?): Int
}

internal interface WindowsEndpointTestSecurity : StdCallLibrary {
    fun GetSecurityInfo(handle: Pointer, type: Int, info: Int, owner: PointerByReference?, group: PointerByReference?,
                        dacl: PointerByReference?, sacl: PointerByReference?, descriptor: PointerByReference): Int
    fun ConvertSidToStringSidW(sid: Pointer, text: PointerByReference): Int
    fun GetAce(acl: Pointer, index: Int, entry: PointerByReference): Int
    fun EqualSid(first: Pointer, second: Pointer): Int
}
