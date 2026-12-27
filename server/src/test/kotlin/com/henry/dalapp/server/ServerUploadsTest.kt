package com.henry.dalapp.server

import com.henry.dalapp.host.HostAttachmentRef
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.HostUploadReceipt
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.Base64
import java.util.UUID

class ServerUploadsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun stagedUploadResumesAndReplaysOnlyIdenticalBlocksWithinItsOwnerAndRun() {
        val root = folder.newFolder().toPath()
        val owner = id()
        val run = id()
        val bytes = ByteArray(HostUpload.BYTES + 29) { (it % 239).toByte() }
        val ref = ref(bytes)
        val first = HostUpload(ref, 0, encode(bytes.copyOfRange(0, HostUpload.BYTES)))
        val last = HostUpload(ref, HostUpload.BYTES.toLong(), encode(bytes.copyOfRange(HostUpload.BYTES, bytes.size)))
        val next = HostUploadReceipt(HostUpload.BYTES.toLong(), false)
        val done = HostUploadReceipt(bytes.size.toLong(), true)
        val receiver = ServerUploads(root)
        assertNull(receiver.receive(owner, run, last))
        assertEquals(next, receiver.receive(owner, run, first))
        assertNull(receiver.resolve(owner, run, listOf(ref)))
        val reopened = ServerUploads(root)
        assertEquals(next, reopened.receive(owner, run, HostUpload(ref)))
        assertEquals(next, reopened.receive(owner, run, first))
        assertNull(reopened.receive(owner, run, first.copy(data = encode(ByteArray(HostUpload.BYTES)))))
        assertNull(reopened.receive(owner, run, first.copy(ref = ref.copy(name = "other.bin"))))
        assertEquals(done, reopened.receive(owner, run, last))
        assertEquals(done, reopened.receive(owner, run, last))
        assertNull(reopened.resolve(id(), run, listOf(ref)))
        assertNull(reopened.resolve(owner, id(), listOf(ref)))
        assertNull(reopened.resolve(owner, run, listOf(ref, ref)))
        assertArrayEquals(bytes, reopened.withCompleted(owner, run, listOf(ref)) {
            Files.readAllBytes(java.nio.file.Path.of(it.single().localPath))
        })
        reopened.discard(owner, run)
        assertNull(reopened.resolve(owner, run, listOf(ref)))
    }

    @Test fun `Windows upload resume rejects a linked partial and sweep ignores a junction`() {
        org.junit.Assume.assumeTrue(windowsHost)
        val root = folder.newFolder().toPath()
        val outside = folder.newFolder().toPath()
        val foreign = Files.write(outside.resolve("other"), ByteArray(HostUpload.BYTES) { 9 })
        val owner = id()
        val run = id()
        val ref = ref(ByteArray(HostUpload.BYTES + 1))
        val uploads = ServerUploads(root)
        assertNotNull(uploads.receive(owner, run, HostUpload(ref, 0, encode(ByteArray(HostUpload.BYTES)))))
        val partial = root.resolve(owner).resolve(run).resolve("${ref.id}.part")
        Files.move(partial, partial.resolveSibling("original"))
        Files.createLink(partial, foreign)
        assertNull(uploads.receive(owner, run, HostUpload(ref, HostUpload.BYTES.toLong(), encode(byteArrayOf(0)))))
        assertArrayEquals(ByteArray(HostUpload.BYTES) { 9 }, Files.readAllBytes(foreign))
        val child = Files.createDirectory(outside.resolve(id()))
        val marker = Files.writeString(child.resolve("marker"), "keep")
        Files.setLastModifiedTime(child, java.nio.file.attribute.FileTime.fromMillis(1))
        withDirectoryAlias(root.resolve(id()), outside) {
            ServerUploads(root).sweepIfDue()
            assertEquals("keep", Files.readString(marker))
        }
    }

    @Test fun rejectsBadHashAndExpiresCompleteAndIncompleteStagingWhileIdle() {
        var time = 1_000_000L
        val root = folder.newFolder().toPath()
        val uploads = ServerUploads(root) { time }
        val owner = id()
        val run = id()
        val expected = byteArrayOf(1, 2, 3)
        val small = ref(expected)
        assertNull(uploads.receive(owner, run, HostUpload(small, 0, encode(byteArrayOf(3, 2, 1)))))
        assertNull(uploads.resolve(owner, run, listOf(small)))
        assertEquals(HostUploadReceipt(0, false), uploads.receive(owner, run, HostUpload(small)))
        assertEquals(HostUploadReceipt(3, true), uploads.receive(owner, run, HostUpload(small, 0, encode(expected))))
        val big = ref(ByteArray(HostUpload.BYTES + 1))
        assertEquals(HostUploadReceipt(HostUpload.BYTES.toLong(), false),
            uploads.receive(owner, run, HostUpload(big, 0, encode(ByteArray(HostUpload.BYTES)))))
        time += 60 * 60 * 1000L
        uploads.sweepIfDue()
        assertNull(uploads.resolve(owner, run, listOf(small)))
        assertEquals(HostUploadReceipt(0, false), uploads.receive(owner, run, HostUpload(big)))
    }

    @Test fun committedFileReaderSupportsRangesAcrossBlockBoundaries() = kotlinx.coroutines.runBlocking {
        val owner = id()
        val run = com.henry.dalapp.host.HostRun(id(), "RUNNING")
        val bytes = ByteArray(HostUpload.BYTES + 17) { (it % 239).toByte() }
        val file = ref(bytes)
        ServerStore(folder.newFolder().toPath()).use { store ->
            assertTrue(store.create(com.henry.dalapp.host.HostAssistant(owner, "Attachment owner", "m")))
            val boundary = HostUpload.BYTES
            assertNotNull(store.uploads.receive(owner, run.id, HostUpload(file, 0, encode(bytes.copyOfRange(0, boundary)))))
            assertNotNull(store.uploads.receive(owner, run.id, HostUpload(file, boundary.toLong(), encode(bytes.copyOfRange(boundary, bytes.size)))))
            val question = com.henry.dalapp.agent.AgentMessage(role = com.henry.dalapp.agent.MessageRole.USER,
                attachments = listOf(file.attachment()))
            store.begin(owner, question, run, incoming = listOf(file))
            val data = store.readTurnAttachment(owner, file.attachment(), (boundary - 2).toLong(), 19)
            assertArrayEquals(bytes.copyOfRange(boundary - 2, bytes.size), data)
            assertNull(store.readTurnAttachment(id(), file.attachment(), (boundary - 2).toLong(), 19))
        }
    }

    private fun ref(bytes: ByteArray) = HostAttachmentRef(id(), "test.bin", "application/octet-stream", bytes.size.toLong(),
        bytes.inputStream().use(::uploadDigest))
    private fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun id() = UUID.randomUUID().toString()
}
