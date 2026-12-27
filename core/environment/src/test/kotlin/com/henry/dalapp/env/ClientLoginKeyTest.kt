package com.henry.dalapp.env

import com.jcraft.jsch.JSch
import org.junit.Assert.*
import org.junit.Test

class ClientLoginKeyTest {
    @Test fun `a fresh restricted login survives sealed storage and proves both possession and the exact application`() {
        val first = ClientLoginKey.generate()
        val bytes = first.encodeForStorage()
        val restored = ClientLoginKey.restore(bytes)
        val transport = JSch()
        try {
            transport.addIdentity("dalapp-client", bytes, null, null)
            assertEquals(1, transport.identityNames.size)
        } finally { bytes.fill(0); transport.removeAllIdentity() }
        val application = "test application".encodeToByteArray()
        val signature = restored.signApplication(application)
        assertEquals(first.publicKey, restored.publicKey)
        assertTrue(ClientLoginKey.verifyApplication(first.publicKey, application, signature))
        assertFalse(ClientLoginKey.verifyApplication(ClientLoginKey.generate().publicKey, application, signature))
        assertFalse(ClientLoginKey.verifyApplication(first.publicKey, byteArrayOf(0), signature))
        assertFalse(ClientLoginKey.validPublicKey(first.publicKey + "\n"))
        assertFalse(ClientLoginKey.validPublicKey("a".repeat(first.publicKey.length)))
    }
}
