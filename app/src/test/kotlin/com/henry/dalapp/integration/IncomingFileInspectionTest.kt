package com.henry.dalapp.integration

import com.henry.dalapp.storage.DalappBackupCodec
import com.henry.dalapp.storage.DalappBackupPayload
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class IncomingFileInspectionTest {
    @Test fun renamedDalappExportAndProtectedExportAreRecognizedByTheirContents() {
        for (password in listOf("", "fixture password")) {
            val output = ByteArrayOutputStream()
            DalappBackupCodec.write(DalappBackupPayload(), output, password)
            assertEquals(IncomingFileKind.Backup, inspectIncomingFile(output.toByteArray().inputStream()))
        }
    }

    @Test fun zipWithOtherManifestAndPublicKeyAreUnverifiedNotProtected() {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("""{"format":"other","name":"fixture"}""".encodeToByteArray())
        }
        assertEquals(IncomingFileKind.Unknown, inspectIncomingFile(output.toByteArray().inputStream()))
        assertEquals(IncomingFileKind.Unknown, classify("-----BEGIN PUBLIC KEY-----\n"))
        assertEquals(IncomingFileKind.Unknown, classify("PK\u0003\u0004short"))
    }

    @Test fun privateKeyContainersAreRecognizedWithoutAFileName() {
        listOf(
            "\uFEFF-----BEGIN OPENSSH PRIVATE KEY-----\r\n",
            "-----BEGIN ENCRYPTED PRIVATE KEY-----\n",
            "-----BEGIN RSA PRIVATE KEY-----\n",
            "---- BEGIN SSH2 ENCRYPTED PRIVATE KEY ----\n",
            "PuTTY-User-Key-File-3: ssh-ed25519\n",
        ).forEach { assertEquals(IncomingFileKind.PrivateKey, classify(it)) }
    }

    @Test fun arbitrarilyLargeInputsConsumeOnlyAPrefix() {
        var bytesRead = 0
        val infinite = object : InputStream() {
            override fun read(): Int = error("Unexpected extra read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                check(bytesRead + len <= INCOMING_FILE_PROBE_BYTES)
                val yielded = minOf(len, 19)
                b.fill(120, off, off + yielded)
                bytesRead += yielded
                return yielded
            }
        }
        assertEquals(IncomingFileKind.Unknown, inspectIncomingFile(infinite))
        assertEquals(INCOMING_FILE_PROBE_BYTES, bytesRead)
    }

    private fun classify(content: String) = inspectIncomingFile(content.byteInputStream())
}
