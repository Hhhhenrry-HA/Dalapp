package com.henry.dalapp.desktop

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.HostUploadReceipt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.swing.JScrollPane
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent

class DesktopFilesTest {
    @get:Rule val folder = TemporaryFolder()
    private val assistantId = UUID.randomUUID().toString()
    private val runId = UUID.randomUUID().toString()
    private val encoder = Base64.getEncoder()
    private fun digest(bytes: ByteArray) = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test fun `only basename and verified blocks go to the draft run`() = runBlocking {
        val bytes = ByteArray(HostUpload.BYTES + 7) { it.toByte() }
        val path = folder.newFile("week.md").toPath()
        Files.write(path, bytes)
        val received = ByteArrayOutputStream()
        val offsets = mutableListOf<Long>()
        val files = DesktopFiles { request ->
            val upload = checkNotNull(request.upload)
            assertEquals(assistantId, request.assistantId)
            assertEquals(runId, request.runId)
            assertEquals("", request.token)
            assertEquals("", request.serverId)
            assertEquals(path.fileName.toString(), upload.ref.name)
            assertEquals(digest(bytes), upload.ref.sha256)
            assertEquals(received.size().toLong(), upload.offset)
            val block = Base64.getDecoder().decode(upload.data)
            assertTrue(block.size <= HostUpload.BYTES)
            offsets.add(upload.offset)
            received.write(block)
            HostReply(true, upload = HostUploadReceipt(received.size().toLong(), received.size() == bytes.size))
        }
        val ref = files.upload(assistantId, listOf(path), runId).single()
        assertTrue(ref.valid())
        assertEquals(listOf(0L, 0L, HostUpload.BYTES.toLong()), offsets)
        assertArrayEquals(bytes, received.toByteArray())
    }

    @Test fun `invalid selection aborts the whole batch before any request`() {
        val file = folder.newFile().apply { writeText("report") }.toPath()
        val directory = folder.newFolder().toPath()
        val files = DesktopFiles { error("Unexpected request") }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { files.upload(assistantId, listOf(file, directory), runId) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { files.upload(assistantId, List(HostUpload.MAX_FILES + 1) { file }, runId) }
        }
    }

    @Test fun `a hard link introduced during transfer cannot yield a reference`() {
        val path = folder.newFile().apply { writeText("report") }.toPath()
        val link = path.resolveSibling("alias")
        val files = DesktopFiles { request ->
            val upload = checkNotNull(request.upload)
            if (upload.data.isEmpty()) HostReply(true, upload = HostUploadReceipt(0, false))
            else {
                Files.createLink(link, path)
                HostReply(true, upload = HostUploadReceipt(upload.ref.size, true))
            }
        }
        assertThrows(IllegalStateException::class.java) { runBlocking { files.upload(assistantId, listOf(path), runId) } }
        assertTrue(Files.isSameFile(path, link))
    }

    @Test fun `premature completion cannot skip the remaining block`() {
        val path = folder.newFile().toPath()
        Files.write(path, ByteArray(HostUpload.BYTES + 1))
        val files = DesktopFiles { request ->
            val upload = checkNotNull(request.upload)
            HostReply(true, upload = if (upload.data.isEmpty()) HostUploadReceipt(0, false)
                else HostUploadReceipt(upload.ref.size, true))
        }
        assertThrows(IllegalStateException::class.java) { runBlocking { files.upload(assistantId, listOf(path), runId) } }
    }

    private fun receipt(bytes: ByteArray) = AgentMessage(
        role = MessageRole.TOOL, toolName = ToolNames.PRESENT, toolStatus = ToolOutcomeStatus.SUCCEEDED,
        content = """{"ok":true,"scope":"workspace","workspace":"local","path":"reports/week.md",
            "serverWorkspaceOutputs":["reports/week.md"],"sizeBytes":${bytes.size},"digest":"${digest(bytes)}"}""",
    )

    @Test fun `only a public successful delivery can produce a read-only passive preview`() = runBlocking {
        val html = "<img src=\"https://example.invalid/remote.png\">"
        val bytes = "# 周报\n$html".encodeToByteArray()
        val row = receipt(bytes)
        val files = DesktopFiles { request ->
            val part = checkNotNull(request.download)
            assertEquals(row.id, part.receiptId)
            assertEquals(0, part.index)
            assertEquals(assistantId, request.assistantId)
            assertFalse(SwingUtilities.isEventDispatchThread())
            HostReply(true, file = HostFileChunk(0, bytes.size.toLong(), encoder.encodeToString(bytes), digest(bytes)))
        }
        assertTrue(files.deliveries(row.copy(privateToTurn = true)).isEmpty())
        assertTrue(files.deliveries(row.copy(isError = true)).isEmpty())
        assertTrue(files.deliveries(row.copy(role = MessageRole.USER)).isEmpty())
        val delivery = files.deliveries(row).single()
        assertEquals("week.md", delivery.name)
        val preview = files.load(assistantId, delivery)
        SwingUtilities.invokeAndWait {
            val scroll = preview.component().components.filterIsInstance<JScrollPane>().single()
            val text = scroll.viewport.view as JTextComponent
            assertFalse(text.isEditable)
            assertTrue(text.text.contains(html))
        }
    }

    @Test fun `changed delivery and corrupted second block are both rejected`() {
        val bytes = ByteArray(HostFileChunk.BYTES + 1) { 1 }
        val row = receipt(bytes)
        for (changed in listOf(true, false)) {
            val offsets = mutableListOf<Long>()
            val files = DesktopFiles { request ->
                val offset = checkNotNull(request.download).offset
                offsets.add(offset)
                val data = if (offset == 0L) bytes.copyOf(HostFileChunk.BYTES) else byteArrayOf(2)
                val hash = if (offset != 0L) null else if (changed) digest(byteArrayOf(2)) else digest(bytes)
                HostReply(true, file = HostFileChunk(offset, bytes.size.toLong(), encoder.encodeToString(data), hash))
            }
            assertThrows(IllegalStateException::class.java) {
                runBlocking { files.load(assistantId, files.deliveries(row).single()) }
            }
            assertEquals(if (changed) listOf(0L) else listOf(0L, HostFileChunk.BYTES.toLong()), offsets)
        }
    }
}
