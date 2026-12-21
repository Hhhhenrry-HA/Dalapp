package com.henry.dalapp.env

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.InputStream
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

    @Test fun warmBridgeChecksEveryAdmissionAndNeverReplaysAfterTruncation() = runBlocking {
        var opens = 0
        var admissions = 0
        var retired = 0
        var sent = 0
        val replies = object : InputStream() {
            var next = ByteArrayInputStream(byteArrayOf())
            override fun available() = next.available()
            override fun read() = next.read()
            override fun read(b: ByteArray, off: Int, len: Int) = next.read(b, off, minOf(len, 2))
        }
        val requests = object : ByteArrayOutputStream() {
            override fun flush() {
                assertEquals("{}\n", toString("UTF-8"))
                reset()
                sent++
                val end = if (sent == 3) "" else "\n"
                replies.next = """{"seq":$sent,"value":"好"}$end""".byteInputStream()
            }
        }
        val client = DalappSshHost.RpcConnection({ opens++; DalappBridge(replies, requests) }, { retired++ })
        suspend fun send() = client.rpc(JsonObject(emptyMap()), 5_000L) { start -> admissions++; start() }
        assertEquals(JsonPrimitive(1), send()["seq"])
        assertEquals(JsonPrimitive(2), send()["seq"])
        assertTrue(runCatching { send() }.exceptionOrNull() is DalappHostOperationUnconfirmed)
        assertTrue(runCatching { send() }.isFailure)
        client.close()
        assertEquals(1, opens)
        assertEquals(3, admissions)
        assertEquals(3, sent)
        assertEquals(1, retired)
    }

    @Test(timeout = 10_000L) fun cancellingPollClosesOnlyItsChannelAndLastLaneReleasesLogin() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val blocked = object : InputStream() {
            override fun read(): Int {
                reading.complete(Unit)
                java.util.concurrent.CountDownLatch(1).await()
                return -1
            }
        }
        var opened = 0
        var retired = 0
        val closed = mutableListOf<Int>()
        val chat = DalappSshHost.RpcConnection({
            val id = ++opened
            val replies = if (id == 1) blocked else object : ByteArrayInputStream("{}\n".encodeToByteArray()) {
                override fun available() = 0
            }
            DalappBridge(replies, ByteArrayOutputStream()) { closed.add(id) }
        }, { retired++ })
        val request = JsonObject(emptyMap())
        val poll = launch { chat.rpc(request) }
        reading.await()
        val writer = checkNotNull(chat.openSibling())
        assertEquals(request, writer.rpc(request))
        poll.cancelAndJoin()
        assertEquals(listOf(1), closed)
        assertEquals(0, retired)
        val download = checkNotNull(writer.openSibling())
        writer.close()
        assertEquals(request, download.rpc(request))
        assertEquals(0, retired)
        download.close()
        download.close()
        assertEquals(listOf(1, 2, 3), closed)
        assertEquals(1, retired)
        assertTrue(download.openSibling() == null)
    }

    @Test(timeout = 10_000L) fun cancellingAReadInvalidatesTheBridgeBeforeAnyNextWrite() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val replies = object : InputStream() {
            override fun read(): Int {
                reading.complete(Unit)
                java.util.concurrent.CountDownLatch(1).await(5, java.util.concurrent.TimeUnit.SECONDS)
                return -1
            }
        }
        val sent = ByteArrayOutputStream()
        var retired = false
        val client = DalappSshHost.RpcConnection({ DalappBridge(replies, sent) }, { retired = true })
        val request = JsonObject(emptyMap())
        val active = launch { client.rpc(request) }
        reading.await()
        active.cancelAndJoin()
        assertTrue(retired)
        assertTrue(runCatching { client.rpc(request) }.isFailure)
        assertEquals("{}\n", sent.toString("UTF-8"))
    }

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
        val relays = listOf("dalapp-server/libexec/dalapp-rpc-amd64", "dalapp-server/libexec/dalapp-rpc-arm64")
        val launcher = "dalapp-server/bin/dalapp-server"
        val runtime = "dalapp-server/lib/runtime.jar"
        val required = listOf(launcher, runtime) + relays
        val good = archive(*required.toTypedArray())
        validateDalappArchive(good, digest(good))
        assertThrows(IOException::class.java) { validateDalappArchive(good, "0".repeat(64)) }
        for (bad in listOf("dalapp-server/lib/../../other", "//dalapp-server/lib/a", "dalapp-server/lib\\a")) {
            val invalid = archive(*(required + bad).toTypedArray())
            assertThrows(IOException::class.java) { validateDalappArchive(invalid, digest(invalid)) }
        }
        for (missing in listOf(launcher) + relays) {
            val incomplete = archive(*(required - missing).toTypedArray())
            assertThrows(IOException::class.java) { validateDalappArchive(incomplete, digest(incomplete)) }
        }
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
