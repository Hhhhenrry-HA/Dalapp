package com.henry.dalapp.env

import com.henry.dalapp.env.SshPrivateKey.Status
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class SshPrivateKeyTest {
    @Test fun readsCompleteKeyAndChecksPassphraseWithoutConnecting() {
        val key = KeyPair.genKeyPair(JSch(), KeyPair.RSA, 2048)
        try {
            val raw = ByteArrayOutputStream().also { key.writePrivateKey(it) }.toString("UTF-8")
            val windows = "\uFEFF" + raw.trimEnd().replace("\n", "\r\n")
            val normalized = checkNotNull(SshPrivateKey.read(windows.byteInputStream()))
            assertEquals(Status.READY, SshPrivateKey.check(normalized))
            assertEquals(Status.INVALID, SshPrivateKey.check(normalized.substringBefore("-----END")))
            val encrypted = ByteArrayOutputStream().also { key.writePrivateKey(it, "test phrase".toByteArray()) }
                .toString("UTF-8")
            assertEquals(Status.NEEDS_PASSPHRASE, SshPrivateKey.check(encrypted))
            assertEquals(Status.CANNOT_UNLOCK, SshPrivateKey.check(encrypted, "incorrect"))
            assertEquals(Status.READY, SshPrivateKey.check(encrypted, "test phrase"))
        } finally { key.dispose() }
    }

    @Test fun publicKeyAndUnreadableContentAreNotPrivateCredentials() {
        assertEquals(Status.PUBLIC_KEY, SshPrivateKey.check("ssh-ed25519 AAAA example"))
        assertEquals(Status.INVALID, SshPrivateKey.check(""))
        assertEquals(Status.INVALID, SshPrivateKey.check("not a key"))
        assertNull(SshPrivateKey.read(ByteArray(1024 * 1024).inputStream()))
    }
}
