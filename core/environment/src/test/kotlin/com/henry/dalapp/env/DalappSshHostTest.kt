package com.henry.dalapp.env

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DalappSshHostTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun inspectionSeparatesReadinessFromExistingInstallation() {
        val ready = parseDalappInspection(inspection())
        assertTrue(ready.ready)
        assertTrue(ready.installed)
        assertFalse(ready.running)
        assertEquals(17, ready.javaVersion)
        assertEquals(1024000L, ready.availableBytes)

        val offline = parseDalappInspection(inspection("Windows", "armv7l", "8", "0", "0", "0", "1", "1", "1"))
        assertTrue(offline.installed)
        assertEquals(DalappHostBlocker.entries.toSet(), offline.blockers.toSet())
        assertThrows(IOException::class.java) { parseDalappInspection("Linux\n17") }
    }

    @Test fun requestLimitIsInUtf8BytesExcludingTheTerminatingNewline() {
        fun request(text: String) = kotlinx.serialization.json.JsonObject(mapOf("text" to JsonPrimitive(text)))
        val overhead = request("").toString().encodeToByteArray().size
        val body = "a".repeat(DalappRpcLimits.MAX_REQUEST_BYTES - overhead - 3)
        val exact = encodeDalappRpc(request(body + "好"))
        assertEquals(DalappRpcLimits.MAX_REQUEST_BYTES + 1, exact.size)
        assertEquals('\n'.code.toByte(), exact.last())
        assertThrows(DalappRequestTooLarge::class.java) { encodeDalappRpc(request(body + "好!")) }
    }

    @Test fun repliesRequireExactlyOneObjectAndDoNotReportPrivateContentInErrors() {
        assertEquals(JsonPrimitive(true), parseDalappRpc("{\"ok\":true}\r\n")["ok"])
        assertEquals(JsonPrimitive(true), parseDalappRpc("{\"ok\":true}\n")["ok"])
        for (bad in listOf("{}", "{}\r", "{}\n\n", "[true]\n", "{}\n{}\n", "private-value\n{}\n", "{\"private-value\":\n")) {
            val error = assertThrows(IOException::class.java) { parseDalappRpc(bad) }
            assertFalse(error.stackTraceToString().contains("private-value"))
        }
    }

    @Test fun uploadRequiresTheApprovedDigestAndCanonicalDistZipLayout() {
        val good = archive("dalapp-server/bin/dalapp-server", "dalapp-server/lib/runtime.jar")
        validateDalappArchive(good, digest(good))
        assertThrows(IOException::class.java) { validateDalappArchive(good, "0".repeat(64)) }
        for (bad in listOf("dalapp-server/lib/../../other", "//dalapp-server/lib/a", "dalapp-server/lib\\a")) {
            val invalid = archive("dalapp-server/bin/dalapp-server", bad)
            assertThrows(IOException::class.java) { validateDalappArchive(invalid, digest(invalid)) }
        }
        val missingLauncher = archive("dalapp-server/lib/runtime.jar")
        assertThrows(IOException::class.java) { validateDalappArchive(missingLauncher, digest(missingLauncher)) }
    }

    @Test fun rejectsAnyStagingPathThatCouldAliasAnotherDirectory() {
        assertTrue(isDalappStage("/home/user with spaces/.dalapp-stage.0123456789"))
        for (bad in listOf("/home/../.dalapp-stage.0123456789", "/home/.dalapp-stage.0123456789/", "/some\npath/.dalapp-stage.0123456789", "relative/.dalapp-stage.0123456789")) {
            assertFalse(isDalappStage(bad))
        }
    }

    @Test fun boundsRepliesAndNeverCollectsStderr() {
        val err = DalappOutput(discard = true)
        val split = DalappOutput()
        val wire = "好\n".encodeToByteArray()
        split.write(wire, 0, 1)
        split.write(wire, 1, wire.size - 1)
        assertEquals("好\n", split.text())
        val invalid = DalappOutput()
        invalid.write(0xff)
        assertThrows(IOException::class.java) { invalid.text() }
        val oversized = ByteArray(DalappRpcLimits.MAX_STDOUT_BYTES + 1)
        err.write(oversized)
        assertEquals("", err.text())
        val out = DalappOutput()
        out.write(oversized)
        assertThrows(IOException::class.java) { out.text() }
    }

    private fun inspection(os: String = "Linux", arch: String = "aarch64", java: String = "17",
        systemd: String = "1", linger: String = "1", tools: String = "1", conflict: String = "0", pending: String = "0", unsupportedData: String = "0") =
        "os=$os\narch=$arch\njava=$java\nsystemd=$systemd\nlinger=$linger\ninstalled=1\nrunning=0\nbytes=1024000\ntools=$tools\nconflict=$conflict\npending=$pending\nunsupported_data=$unsupportedData\n"

    private fun archive(vararg names: String): File = tmp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            names.forEach { name ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(1)
                zip.closeEntry()
            }
        }
    }

    private fun digest(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        .joinToString("") { "%02x".format(it) }
}
