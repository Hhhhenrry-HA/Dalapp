package com.henry.dalapp.storage

import com.henry.dalapp.host.FamilyEndpoint
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.util.Base64
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FamilyKeysTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun store(root: File = temporary.newFolder()): FamilyKeys = FamilyKeys(root,
        seal = { Base64.getEncoder().encodeToString(it.encodeToByteArray()) },
        unseal = { String(Base64.getDecoder().decode(it), Charsets.UTF_8) },
    )

    @Test fun `pending key survives reopen and confirmation preserves identity`() {
        val root = temporary.newFolder()
        val endpoint = endpoint()
        val first = store(root).create(endpoint, "client-1", "Phone")
        assertFalse(first.confirmed)

        val reopened = store(root).load().single()
        assertEquals(endpoint, reopened.endpoint)
        assertEquals(first.key.public.encoded.toList(), reopened.key.public.encoded.toList())
        assertNull(reopened.login)

        store(root).confirm(endpoint.serverId, "client-1")
        store(root).confirm(endpoint.serverId, "client-1")
        val confirmed = store(root).load().single()
        assertTrue(confirmed.confirmed)
        assertEquals(first.key.public.encoded.toList(), confirmed.key.public.encoded.toList())
    }

    @Test fun `a host cannot have duplicate authorization and stale client cannot remove replacement`() {
        val root = temporary.newFolder()
        val endpoint = endpoint()
        val first = store(root).create(endpoint, "client-1", "First")
        assertThrows(FileAlreadyExistsException::class.java) { store(root).create(endpoint, "client-2", "Duplicate") }
        store(root).remove(endpoint.serverId, "other-client")
        assertEquals(1, store(root).load().size)
        assertThrows(FileAlreadyExistsException::class.java) { store(root).create(endpoint(), "client-1", "Other host") }
        store(root).remove(endpoint.serverId, first.clientId)
        assertTrue(store(root).load().isEmpty())
        val replacement = store(root).create(endpoint, "client-3", "Replacement")
        assertThrows(Exception::class.java) { store(root).confirm(endpoint.serverId, first.clientId) }
        assertFalse(store(root).load().single().confirmed)
        assertNotEquals(first.key.public.encoded.toList(), replacement.key.public.encoded.toList())
    }

    @Test fun `VPS client and login keys survive restart together`() {
        val root = temporary.newFolder()
        val endpoint = FamilyEndpoint("vps.example.com", 22, UUID.randomUUID().toString(),
            "SHA256:" + "A".repeat(43), "dalapp")
        val initial = store(root).create(endpoint, "vps-client", "VPS")
        val initialLogin = checkNotNull(initial.login)

        val reopened = store(root).load().single()
        assertEquals(initial.key.public.encoded.toList(), reopened.key.public.encoded.toList())
        assertEquals(initialLogin.publicKey, reopened.login?.publicKey)
        assertEquals(endpoint, reopened.endpoint)
    }

    @Test fun `corruption fails closed and never resets the record`() {
        val root = temporary.newFolder()
        val endpoint = endpoint()
        store(root).create(endpoint, "client-1", "Private label")
        val record = File(root, "family-keys")
        val bytes = record.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        record.writeBytes(bytes)
        assertThrows(Exception::class.java) { store(root).load() }
        assertThrows(Exception::class.java) { store(root).create(endpoint(), "client-2", "Other") }
        assertEquals(bytes.toList(), record.readBytes().toList())
    }

    private fun endpoint() = FamilyEndpoint("192.168.1.2", 24451, UUID.randomUUID().toString(), "ab".repeat(32))
}
