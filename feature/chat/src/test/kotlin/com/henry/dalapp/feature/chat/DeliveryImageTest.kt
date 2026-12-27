package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolStep
import android.content.Context
import com.henry.dalapp.parity.samplePng
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.GROUP_FILE_MIME
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.WorkspaceOutput
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.ui.components.decodeDeliveryImage
import com.henry.dalapp.ui.components.thumbnail
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeliveryImageTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val png = samplePng()
    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun digest(bytes: ByteArray) = base64(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test fun samePngDecodesFromAnOpaqueCopyAndBothWorkspaceOwnersAllowProbing() = runTest {
        val file = temp.newFile("no-extension").apply { writeBytes(png) }
        val copy = MessageAttachment(name = "result", mimeType = GROUP_FILE_MIME, localPath = file.path, sizeBytes = file.length())
        assertTrue(copy.canPreviewGroupCopy())
        assertFalse(copy.copy(localPath = "").canPreviewGroupCopy())
        assertFalse(copy.copy(awaitingReview = true).canPreviewGroupCopy())
        val local = requireNotNull(decodeDeliveryImage(file, copy.sizeBytes))
        assertEquals("image/png", local.mimeType)
        assertEquals(12, local.bitmap.width)
        assertEquals(AttachmentKind.BINARY, copy.kind)
        assertEquals(GROUP_FILE_MIME, copy.mimeType)

        for ((owner, field) in listOf(EnvironmentKind.LOCAL_WORKSPACE to "localWorkspaceOutputs",
            EnvironmentKind.SERVER_WORKSPACE to "serverWorkspaceOutputs")) {
            val receipt = AgentMessage(role = MessageRole.TOOL, toolName = ToolNames.PRESENT, toolStatus = ToolOutcomeStatus.SUCCEEDED,
                content = """{"ok":true,"workspace":"local","scope":"workspace","$field":["result"],"path":"result","sizeBytes":${png.size},"digest":"${digest(png)}"}""")
            fun links(row: AgentMessage) = deliveryLinks(listOf(ToolStep(row, null, row, ToolOutcomeStatus.SUCCEEDED)), owner)
            assertTrue(links(receipt.copy(privateToTurn = true)).isEmpty())
            assertTrue(links(receipt.copy(isStreaming = true)).isEmpty())
            val link = links(receipt).single()
            assertEquals(png.size.toLong(), link.output.sizeBytes)
            assertTrue(link.output.canProbeImage())
            if (owner == EnvironmentKind.SERVER_WORKSPACE) {
                for (task in listOf("", "task-run")) {
                    val requests = mutableListOf<HostFileRequest>()
                    val source = VisibleDelivery(link.output) { preview ->
                        link.hostedFile(context, task, preview) { request ->
                            requests.add(request)
                            HostFileChunk(0, file.length(), base64(png), digest(png))
                        }
                    }
                    val staged = requireNotNull(source.load(preview = true))
                    assertEquals(12, staged.thumbnail(file.length())?.bitmap?.width)
                    assertTrue(requireNotNull(source.load(preview = false)).matchesVersion(file.length(), digest(png)))
                    assertEquals(listOf(HostFileRequest(receipt.id, 0, taskRunId = task)), requests)
                }
            }
        }
    }

    @Test fun failedOrReplacedProductNeverPublishesWrongBytesAndRetryReadsTheSameReceipt() = runTest {
        val output = WorkspaceOutput("same.png", digest(png), png.size.toLong())
        val link = DeliveryLink(output, "receipt", 0)
        val requests = mutableListOf<HostFileRequest>()
        val source = VisibleDelivery(output) { preview ->
            link.hostedFile(context, "run", preview) { request ->
                requests.add(request)
                val replaced = png.clone().apply { this[lastIndex] = (last() + 1).toByte() }
                when (requests.size) {
                    1 -> throw IOException()
                    2 -> HostFileChunk(0, replaced.size.toLong(), base64(replaced), digest(replaced))
                    3 -> HostFileChunk(0, replaced.size.toLong(), base64(replaced), digest(png))
                    else -> HostFileChunk(0, png.size.toLong(), base64(png), digest(png))
                }
            }
        }
        repeat(3) { assertTrue(runCatching { source.load(preview = true) }.isFailure) }
        assertEquals("image/png", source.load(preview = true)?.thumbnail(png.size.toLong())?.mimeType)
        assertEquals(List(4) { HostFileRequest("receipt", 0, taskRunId = "run") }, requests)
    }

    @Test fun ordinaryOversizeAndFakeImagesDoNotTriggerUnboundedReads() = runTest {
        val invalid = temp.newFile("fake.png").apply { writeBytes(png.copyOf(8)) }
        assertNull(decodeDeliveryImage(invalid))
        val large = WorkspaceOutput("huge.png", digest(png), MessageAttachment.MAX_BYTES + 1)
        for (output in listOf(WorkspaceOutput("automatic.png"), large)) {
            assertNull(DeliveryLink(output, "receipt", 0).hostedFile(context, "", true) { error("unexpected read") })
        }
        val payload = ByteArray(HostFileChunk.BYTES + 1)
        val binary = WorkspaceOutput("opaque", digest(payload), payload.size.toLong())
        var reads = 0
        assertNull(DeliveryLink(binary, "receipt", 0).hostedFile(context, "", true) {
            reads++
            HostFileChunk(0, payload.size.toLong(), base64(payload.copyOf(HostFileChunk.BYTES)), binary.digest)
        })
        assertEquals(1, reads)
    }
}
