package com.henry.dalapp.server

import com.henry.dalapp.host.ClientIdentity
import com.henry.dalapp.host.FamilyEndpoint
import com.sun.jna.Native
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.security.Signature
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WindowsClientKeysTest {
    @get:Rule val temporary = TemporaryFolder()

    @Before fun windows() = assumeTrue(windowsHost && Native.POINTER_SIZE == 8)

    @Test fun `an unconfirmed key survives restart and confirmation retains the key and endpoint`() {
        val root = root()
        val endpoint = endpoint()
        val id = id()
        val label = "家里的电脑"
        val initial = WindowsClientKeys(root).create(endpoint, id, label)
        assertFalse(initial.confirmed)

        val reopened = WindowsClientKeys(root).load().single()
        assertFalse(reopened.confirmed)
        assertEquals(endpoint, reopened.endpoint)
        assertEquals(id, reopened.clientId)
        assertEquals(label, reopened.label)
        assertEquals(ClientIdentity.encode(initial.key.public), ClientIdentity.encode(reopened.key.public))
        assertNotNull(ClientIdentity.decode(ClientIdentity.encode(reopened.key.public)))
        val proof = Signature.getInstance("SHA256withECDSA").run {
            initSign(reopened.key.private)
            update(byteArrayOf(1))
            sign()
        }
        assertTrue(Signature.getInstance("SHA256withECDSA").run {
            initVerify(initial.key.public)
            update(byteArrayOf(1))
            verify(proof)
        })

        val reopenedStore = WindowsClientKeys(root)
        reopenedStore.confirm(endpoint.serverId, id)
        reopenedStore.confirm(endpoint.serverId, id)
        val confirmed = WindowsClientKeys(root).load().single()
        assertTrue(confirmed.confirmed)
        assertEquals(endpoint, confirmed.endpoint)
        assertEquals(ClientIdentity.encode(initial.key.public), ClientIdentity.encode(confirmed.key.public))
        assertFalse(confirmed.toString().contains(label))
        assertFalse(confirmed.toString().contains(ClientIdentity.encode(confirmed.key.public)))
    }

    @Test fun `VPS login and application keys stay sealed together across restart and removal`() {
        val root = root()
        val endpoint = FamilyEndpoint("server.example", 22, id(), "SHA256:" + "A".repeat(43), "reader")
        val initial = WindowsClientKeys(root).create(endpoint, id(), "VPS")
        val login = checkNotNull(initial.login)
        val raw = login.encodeForStorage()
        try { assertFalse(Files.readAllBytes(records(root).single()).containsBytes(raw)) } finally { raw.fill(0) }
        val invite = com.henry.dalapp.host.ClientInvitation(initial.clientId, id(), endpoint.vpsBinding)
        val application = com.henry.dalapp.host.VpsApplication.create(com.henry.dalapp.host.FamilyInvite(endpoint, invite),
            "Desk", initial.key, login)
        fun reopened() = WindowsClientKeys(root).load().single()
        assertEquals(login.publicKey, reopened().login?.publicKey)
        WindowsClientKeys(root).confirm(endpoint.serverId, initial.clientId)
        val saved = reopened()
        assertTrue(saved.confirmed)
        com.henry.dalapp.host.FamilySession(saved.endpoint, saved.clientId, saved.key, saved.login).use {
            assertTrue(it.viaSsh)
            assertEquals(application.checkCode, it.checkCode)
        }
        WindowsClientKeys(root).remove(endpoint.serverId, saved.clientId)
        assertTrue(WindowsClientKeys(root).load().isEmpty())
    }

    @Test fun `only one window can add a grant for a host and other hosts get independent keys`() {
        val root = root()
        val endpoint = endpoint()
        val otherWindow = endpoint.copy(port = endpoint.port + 1)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = listOf(endpoint, otherWindow).map { choice ->
                pool.submit(Callable {
                    check(start.await(10, SECONDS))
                    try { WindowsClientKeys(root).create(choice, id(), "Home") }
                    catch (_: FileAlreadyExistsException) { null }
                })
            }
            start.countDown()
            val winner = results.map { it.get(10, SECONDS) }.filterNotNull().single()
            val store = WindowsClientKeys(root)
            val saved = store.load().single()
            assertEquals(winner.endpoint, saved.endpoint)
            assertEquals(winner.clientId, saved.clientId)
            store.confirm(endpoint.serverId, saved.clientId)
            assertThrows(FileAlreadyExistsException::class.java) { store.create(otherWindow, id(), "Other window") }
            val other = store.create(endpoint(), saved.clientId, "Another host")
            assertNotEquals(ClientIdentity.encode(saved.key.public), ClientIdentity.encode(other.key.public))
            assertEquals(2, store.load().size)
        } finally { pool.shutdownNow() }
    }

    @Test fun `removal is scoped to the exact client and a stale window cannot touch its replacement`() {
        val root = root()
        val store = WindowsClientKeys(root)
        val endpoint = endpoint()
        val first = store.create(endpoint, id(), "First")
        val unaffected = store.create(endpoint(), first.clientId, "Unaffected host")
        store.confirm(endpoint.serverId, first.clientId)
        store.remove(endpoint.serverId, first.clientId)
        store.remove(endpoint.serverId, first.clientId)
        assertEquals(unaffected.endpoint, WindowsClientKeys(root).load().single().endpoint)

        val replacement = store.create(endpoint, id(), "Replacement")
        store.remove(endpoint.serverId, first.clientId)
        assertThrows(IOException::class.java) { store.confirm(endpoint.serverId, first.clientId) }
        val current = store.load().single { it.endpoint == endpoint }
        assertFalse(current.confirmed)
        assertEquals(replacement.clientId, current.clientId)
        store.remove(endpoint.serverId, current.clientId)
        store.remove(unaffected.endpoint.serverId, unaffected.clientId)
        assertTrue(WindowsClientKeys(root).load().isEmpty())
        assertTrue(records(root).isEmpty())
    }

    @Test fun `credentials are sealed at rest and a tampered grant fails closed`() {
        val root = root()
        val endpoint = endpoint()
        val label = "private display label"
        val store = WindowsClientKeys(root)
        val key = store.create(endpoint, id(), label)
        val record = records(root).single()
        val bytes = Files.readAllBytes(record)
        val privateBytes = key.key.private.encoded
        try { assertFalse(bytes.containsBytes(privateBytes)) } finally { privateBytes.fill(0) }
        assertFalse(bytes.containsBytes(label.encodeToByteArray()))
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
        Files.write(record, bytes)
        assertThrows(IOException::class.java) { store.load() }
        assertThrows(FileAlreadyExistsException::class.java) { store.create(endpoint, id(), "Duplicate") }
        assertArrayEquals(bytes, Files.readAllBytes(record))
    }

    @Test fun `junctions in the directory chain cannot redirect any store operation`() {
        val target = temporary.newFolder("other-location").toPath()
        val alias = root()
        val endpoint = endpoint()
        val id = id()
        for (targetRoot in listOf(alias, alias.resolve("nested"))) {
            withDirectoryAlias(alias, target) {
                val store = WindowsClientKeys(targetRoot)
                assertThrows(IOException::class.java) { store.load() }
                assertThrows(IOException::class.java) { store.create(endpoint, id, "Home") }
                assertThrows(IOException::class.java) { store.confirm(endpoint.serverId, id) }
                assertThrows(IOException::class.java) { store.remove(endpoint.serverId, id) }
            }
            assertTrue(Files.newDirectoryStream(target).use { !it.iterator().hasNext() })
        }
    }

    @Test fun `hard-linked replacement of a record is never read renamed or removed`() {
        val root = root()
        val endpoint = endpoint()
        val id = id()
        val store = WindowsClientKeys(root)
        store.create(endpoint, id, "Home")
        val record = records(root).single()
        val outside = temporary.root.toPath().resolve("other-record")
        Files.move(record, outside)
        Files.createLink(record, outside)
        val expected = Files.readAllBytes(outside)
        assertThrows(IOException::class.java) { store.load() }
        assertThrows(IOException::class.java) { store.confirm(endpoint.serverId, id) }
        assertThrows(IOException::class.java) { store.remove(endpoint.serverId, id) }
        assertArrayEquals(expected, Files.readAllBytes(outside))
        assertTrue(Files.isSameFile(record, outside))
    }

    private fun root(): Path = temporary.root.toPath().resolve("isolated-client-keys")
    private fun id() = UUID.randomUUID().toString()
    private fun endpoint() = FamilyEndpoint("192.168.1.2", 24451, id(), "ab".repeat(32))

    // Identify nonempty payloads for corruption/alias fault injection, not by the file naming format.
    private fun records(root: Path): List<Path> = Files.newDirectoryStream(root).use { paths ->
        paths.filter { Files.isRegularFile(it) && Files.size(it) > 0 }
    }

    private fun ByteArray.containsBytes(bytes: ByteArray) = (0..size - bytes.size).any { offset ->
        bytes.indices.all { this[offset + it] == bytes[it] }
    }
}
