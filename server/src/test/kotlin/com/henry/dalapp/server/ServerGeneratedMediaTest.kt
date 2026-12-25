package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.host.copyTo
import com.henry.dalapp.tasks.TaskRepeat
import com.henry.dalapp.tasks.TaskTiming
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID

class ServerGeneratedMediaTest {
    @get:Rule val folder = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()
    private val owner = id()
    private val other = id()
    private val run = HostRun(id(), "RUNNING")
    private val question = AgentMessage(role = MessageRole.USER, content = "question")

    @Test fun committedMediaStreamsInChunksButOtherOwnersAndUncommittedReceiptsCannotReadIt() = runBlocking {
        val root = folder.newFolder().toPath()
        val data = ByteArray(HostFileChunk.BYTES + 29) { (it % 251).toByte() }
        ServerStore(root).use { store ->
            assertTrue(store.create(HostAssistant(owner, "File owner", "m")))
            assertTrue(store.create(HostAssistant(other, "Another assistant", "m")))
            store.begin(owner, question, run)
            val media = store.saveGeneratedMedia(owner, run.id, "voice.mp3", "audio/mpeg", data, "Hello")
            val request = HostFileRequest(attachmentId = media.id)
            assertEquals("", media.localPath)
            assertEquals(AttachmentKind.BINARY, media.kind)
            assertEquals("Hello", media.transcript)
            assertNull(store.generatedMediaChunk(owner, request))
            val receipt = AgentMessage(role = MessageRole.TOOL, content = "{}", attachments = listOf(media))
            assertThrows(IllegalStateException::class.java) {
                store.publish(owner, run, listOf(receipt.copy(attachments = listOf(media.copy(name = "altered.mp3")))))
            }
            assertNull(store.message(owner, receipt.id, ""))
            assertNull(store.generatedMediaChunk(owner, request))
            store.publish(owner, run, listOf(receipt))
            assertEquals(listOf(media), store.page(owner, null, null, store.tail(owner), "").rows.last().attachments)
            assertNull(store.generatedMediaChunk(other, request))
            assertNull(store.generatedMediaChunk(owner, request.copy(receiptId = receipt.id)))
            assertNull(store.generatedMediaChunk(owner, request.copy(attachmentId = "../../data")))
            assertNull(store.generatedMediaChunk(owner, request.copy(offset = 1L)))
            assertNull(store.generatedMediaChunk(owner, request.copy(offset = 2L * HostFileChunk.BYTES)))
            val output = ByteArrayOutputStream()
            request.copyTo(output, media.sizeBytes) { checkNotNull(store.generatedMediaChunk(owner, it)) }
            assertArrayEquals(data, output.toByteArray())
            assertArrayEquals(data, store.readGeneratedMedia(owner, media))
            assertThrows(IOException::class.java) { store.readGeneratedMedia(other, media) }
            assertThrows(IOException::class.java) { store.readGeneratedMedia(owner, media.copy(sizeBytes = 1)) }
            store.publish(owner, run.copy(status = "SUCCEEDED"), finished = true)
        }
        assertEquals(1, count(root, "generated_media"))
        assertEquals(2, count(root, "generated_media_block"))
        ServerStore(root).use { store -> store.retire(owner) }
        assertEquals(0, count(root, "generated_media"))
        assertEquals(0, count(root, "generated_media_block"))
    }

    @Test fun paidWorkIsReadableForInspectionButOnlyPublishedByTheAcceptedCheck() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            store.create(HostAssistant(owner, "Owner", "m"))
            store.begin(owner, question, run)
            val bytes = byteArrayOf(12, 34)
            val voice = store.saveGeneratedMedia(owner, run.id, "clip.mp3", "audio/mpeg", bytes, "Hello")
            val held = voice.copy(awaitingReview = true)
            val speech = com.henry.dalapp.agent.ToolCall("voice", com.henry.dalapp.agent.GENERATE_SPEECH_TOOL, "{}")
            val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(speech))
            val receipt = AgentMessage(role = MessageRole.TOOL, toolName = speech.name, toolCallId = speech.id,
                toolStatus = com.henry.dalapp.agent.ToolOutcomeStatus.SUCCEEDED, attachments = listOf(held))
            store.publish(owner, run, listOf(batch, receipt))
            val request = HostFileRequest(attachmentId = voice.id)
            val epoch = store.readHistory { historyEpoch(owner) }
            assertArrayEquals(bytes, store.readGeneratedMedia(owner, held))
            assertTrue(store.page(owner, null, null, store.tail(owner), "").rows.last().attachments.isEmpty())
            assertNull(store.generatedMediaChunk(owner, request))
            assertEquals(question.id, store.rosterRecords().first.getValue(owner).id)
            val plan = com.henry.dalapp.agent.ToolCall("checked", com.henry.dalapp.agent.TASK_PLAN_TOOL_NAME,
                """{"goal":"Speak","steps":[{"title":"Record","status":"completed"}],"criteria":[{"title":"Complete","met":true}],"status":"completed"}""")
            val check = receipt.copy(id = id(), toolName = plan.name, toolCallId = plan.id, content = plan.argumentsJson, attachments = emptyList())
            store.publish(owner, run, listOf(batch.copy(id = id(), toolCalls = listOf(plan))))
            assertThrows(IllegalStateException::class.java) {
                store.publish(owner, run, listOf(check.copy(isError = true)), reviewedMedia = setOf(receipt.id))
            }
            assertNull(store.generatedMediaChunk(owner, request))
            store.publish(owner, run, listOf(check), reviewedMedia = setOf(receipt.id))
            assertNotEquals(epoch, store.readHistory { historyEpoch(owner) })
            assertEquals(listOf(voice), store.page(owner, null, null, store.tail(owner), "").rows.single { it.id == receipt.id }.attachments)
            assertNotNull(store.generatedMediaChunk(owner, request))
            assertEquals(receipt.id, store.rosterRecords().first.getValue(owner).id)
        }
    }

    @Test fun privateRosterUsesOnlyPublishedProductsFromMatchingSuccessfulReceipts() {
        val root = folder.newFolder().toPath()
        ServerStore(root).use { store ->
            assertTrue(store.create(HostAssistant(owner, "Owner", "m")))
            store.begin(owner, question, run)
            val voice = store.saveGeneratedMedia(owner, run.id, "private-name.mp3", "audio/mpeg", byteArrayOf(42), "private transcript")
            val speech = com.henry.dalapp.agent.GENERATE_SPEECH_TOOL
            val present = com.henry.dalapp.agent.PRESENT_TOOL_NAME
            val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(
                com.henry.dalapp.agent.ToolCall("voice", speech, "{}"), com.henry.dalapp.agent.ToolCall("file", present, "{}"),
            ))
            val response = AgentMessage(role = MessageRole.TOOL, toolCallId = "voice", toolName = speech,
                toolStatus = com.henry.dalapp.agent.ToolOutcomeStatus.SUCCEEDED, attachments = listOf(voice), createdAt = 20L)
            store.publish(owner, run, listOf(batch, response))
            val first = store.rosterRecords().first.getValue(owner)
            assertEquals(response.id, first.id)
            assertEquals(com.henry.dalapp.agent.PreviewKind.VOICE, first.kind)
            assertEquals("", first.text)

            val path = "private-folder/report.pdf"
            val digest = java.util.Base64.getEncoder().encodeToString(ByteArray(32))
            val file = response.copy(id = id(), toolCallId = "file", toolName = present, attachments = emptyList(), createdAt = 10L,
                content = """{"ok":true,"scope":"workspace","workspace":"local","path":"$path","digest":"$digest","sizeBytes":42,"serverWorkspaceOutputs":["$path"]}""")
            store.publish(owner, run.copy(status = "SUCCEEDED"), listOf(file), finished = true)
            val last = store.rosterRecords().first.getValue(owner)
            assertEquals(file.id, last.id)
            assertEquals(file.id, last.lastIncomingId)
            assertEquals(10L, last.createdAt)
            assertEquals(2, last.incoming)
            assertEquals(com.henry.dalapp.agent.PreviewKind.FILE, last.kind)
            assertEquals("report.pdf", last.text)
        }
    }

    @Test fun failedGroupAfterHandbackCannotDownloadEvenAnEarlierProductById() {
        val group = run.copy(groupId = id())
        ServerStore(folder.newFolder().toPath()).use { store ->
            store.create(HostAssistant(owner, "Group member", "m"))
            store.beginGroup(owner, question, group, id(), "snapshot")
            val voice = store.saveGeneratedMedia(owner, group.id, "voice.mp3", "audio/mpeg", byteArrayOf(4), "Hello")
            val product = AgentMessage(role = MessageRole.TOOL, toolName = com.henry.dalapp.agent.GENERATE_SPEECH_TOOL,
                toolStatus = com.henry.dalapp.agent.ToolOutcomeStatus.SUCCEEDED, attachments = listOf(voice))
            val plan = com.henry.dalapp.agent.ToolCall("p", com.henry.dalapp.agent.TASK_PLAN_TOOL_NAME,
                """{"goal":"Speak","steps":[{"title":"Verify","status":"pending"}],"status":"waiting","reason":"Which voice?"}""")
            store.publish(owner, group, listOf(product, AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(plan)),
                product.copy(id = id(), toolName = plan.name, toolCallId = plan.id, content = plan.argumentsJson, attachments = emptyList())))
            store.finishRun(owner, group, "INTERRUPTED", "interrupted")
            val stopped = checkNotNull(store.runState(owner, group.id))
            assertNull(store.withRecoverableMedia(owner, stopped).groupOutput)
            assertNull(store.generatedMediaChunk(owner, HostFileRequest(groupRunId = group.id, attachmentId = voice.id)))
        }
    }

    @Test fun failedInterruptedAndStoppedGroupsListExactlyTheProductsDownloadableByTheOriginalRun() {
        for (status in listOf("FAILED", "INTERRUPTED", "STOPPED")) {
            val root = folder.newFolder().toPath()
            val group = run.copy(groupId = id())
            val (products, excluded) = ServerStore(root).use { store ->
                store.create(HostAssistant(owner, "Group member", "m"))
                store.create(HostAssistant(other, "Other member", "m"))
                store.beginGroup(owner, question, group, id(), "snapshot")
                val image = store.saveGeneratedMedia(owner, group.id, "new.png", "image/png", byteArrayOf(5))
                val voice = store.saveGeneratedMedia(owner, group.id, "reply.mp3", "audio/mpeg", byteArrayOf(42), "Hello")
                val file = store.saveGroupFile(owner, group.id, "result.bin", com.henry.dalapp.agent.GROUP_FILE_MIME, byteArrayOf(7))
                val preview = store.saveGeneratedMedia(owner, group.id, "preview.png", "image/png", byteArrayOf(14))
                val held = store.saveGeneratedMedia(owner, group.id, "held.png", "image/png", byteArrayOf(15))
                val staged = store.saveGroupFile(owner, group.id, "staged.bin", com.henry.dalapp.agent.GROUP_FILE_MIME, byteArrayOf(55))
                fun receipt(tool: String, media: MessageAttachment) = AgentMessage(role = MessageRole.TOOL,
                    toolStatus = com.henry.dalapp.agent.ToolOutcomeStatus.SUCCEEDED, toolName = tool, attachments = listOf(media))
                assertThrows(IllegalStateException::class.java) {
                    store.publish(owner, group, listOf(receipt(com.henry.dalapp.agent.READ_OFFICE_TOOL_NAME, file)))
                }
                store.publish(owner, group, listOf(
                    receipt(com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME, image),
                    receipt(com.henry.dalapp.agent.GENERATE_SPEECH_TOOL, voice),
                    receipt(com.henry.dalapp.agent.PRESENT_TOOL_NAME, file),
                    receipt(com.henry.dalapp.agent.READ_OFFICE_TOOL_NAME, preview),
                    receipt(com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME, held.copy(awaitingReview = true)),
                ))
                val saved = listOf(image, voice, file)
                val hidden = listOf(preview, held, staged)
                for (media in saved + hidden) {
                    assertNull(store.generatedMediaChunk(owner, HostFileRequest(groupRunId = group.id, attachmentId = media.id)))
                }
                store.finishRun(owner, group, status, "error", AgentMessage(role = MessageRole.ASSISTANT, content = "draft"))
                saved to hidden
            }
            ServerStore(root).use { store ->
                val terminal = checkNotNull(store.runState(owner, group.id))
                val recovered = store.withRecoverableMedia(owner, terminal)
                assertEquals(status, recovered.status)
                assertEquals(com.henry.dalapp.agent.GroupOutput("", emptyList(), attachments = products), recovered.groupOutput)
                assertEquals(recovered, store.withRecoverableMedia(owner, terminal))
                assertNull(store.withRecoverableMedia(owner, recovered.copy(id = id())).groupOutput)
                assertNull(store.withRecoverableMedia(owner, recovered.copy(groupId = id())).groupOutput)
                assertNull(store.withRecoverableMedia(other, recovered).groupOutput)
                val downloadable = (products + excluded).filter { media ->
                    val request = HostFileRequest(groupRunId = group.id, attachmentId = media.id)
                    assertNull(store.generatedMediaChunk(owner, request.copy(groupRunId = "")))
                    assertNull(store.generatedMediaChunk(owner, request.copy(groupRunId = id())))
                    assertNull(store.generatedMediaChunk(other, request))
                    store.generatedMediaChunk(owner, request) != null
                }
                assertEquals(products, downloadable)
            }
        }
    }

    @Test fun groupReplyAndItsMediaSurviveRestartUntilTheGroupIsDeleted() {
        val root = folder.newFolder().toPath()
        val group = run.copy(groupId = id())
        val bytes = "voice data".encodeToByteArray()
        val published = ServerStore(root).use { store ->
            store.create(HostAssistant(owner, "Group member", "m"))
            store.beginGroup(owner, question, group, id(), "snapshot")
            val voice = store.saveGeneratedMedia(owner, group.id, "reply.mp3", "audio/mpeg", bytes, "Hello")
            store.publish(owner, group, listOf(AgentMessage(role = MessageRole.TOOL, attachments = listOf(voice))))
            val output = com.henry.dalapp.agent.GroupOutput("", emptyList(), attachments = listOf(voice))
            store.finishRun(owner, group.copy(groupOutput = output), "SUCCEEDED", "")
            output
        }
        ServerStore(root).use { store ->
            val output = checkNotNull(store.runState(owner, group.id)?.groupOutput)
            assertEquals(published, output)
            assertTrue(store.history(owner).isEmpty())
            val media = output.attachments.single()
            assertArrayEquals(bytes, store.readGeneratedMedia(owner, media))
            store.deleteGroup(owner, group.groupId)
            assertNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = media.id)))
        }
    }

    @Test fun endingInterruptedRunDropsStagingAndDeletingTaskDropsPublishedMedia() {
        val root = folder.newFolder().toPath()
        lateinit var receipt: MessageAttachment
        val task = HostTask(id(), "Report", "Run it", TaskTiming("2030-01-01T09:00", "UTC", TaskRepeat.INTERVAL),
            "m", ApprovalMode.ASK, nextAt = 1L)
        val taskRun = run.copy(taskId = task.id, startedAt = 1L)
        ServerStore(root).use { store ->
            store.create(HostAssistant(owner, "Reporter", "m"))
            store.createTask(owner, task)
            store.begin(owner, question, taskRun, task)
            receipt = store.saveGeneratedMedia(owner, run.id, "cover.png", "image/png", byteArrayOf(1, 3))
            store.saveGeneratedMedia(owner, run.id, "discard.wav", "audio/wav", byteArrayOf(2, 4))
            store.publish(owner, taskRun, listOf(AgentMessage(role = MessageRole.TOOL, attachments = listOf(receipt))))
        }
        assertEquals(2, count(root, "generated_media_block"))
        ServerStore(root).use { store ->
            val (recoveredOwner, recovered) = store.activeRuns().single()
            store.finishRun(recoveredOwner, recovered, "INTERRUPTED", "Interrupted")
            assertArrayEquals(byteArrayOf(1, 3), store.readGeneratedMedia(owner, receipt))
            assertNotNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = receipt.id)))
            assertEquals(1, count(root, "generated_media_block"))
            store.updateTask(owner, checkNotNull(store.task(owner, task.id)), null)
            assertNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = receipt.id)))
        }
        assertEquals(0, count(root, "generated_media_block"))
    }

    @Test fun groupFinishingRemovesOnlyUploadedBytesAndRetainsTheQuestionAndRetryKey() {
        for (status in listOf("SUCCEEDED", "STOPPED", "FAILED", "INTERRUPTED")) {
            val root = folder.newFolder().toPath()
            val group = run.copy(groupId = id())
            val bytes = "group input".encodeToByteArray()
            val ref = com.henry.dalapp.host.HostAttachmentRef(id(), "input.txt", "text/plain", bytes.size.toLong(),
                bytes.inputStream().use(::uploadDigest))
            val questionWithFile = question.copy(attachments = listOf(ref.attachment()))
            val replyBytes = byteArrayOf(42)
            val saved = ServerStore(root).use { store ->
                assertTrue(store.create(HostAssistant(owner, "Group member", "m")))
                val upload = com.henry.dalapp.host.HostUpload(ref, data = java.util.Base64.getEncoder().encodeToString(bytes))
                assertEquals(true, store.uploads.receive(owner, group.id, upload)?.complete)
                store.beginGroup(owner, questionWithFile, group, id(), "snapshot", incoming = listOf(ref))
                store.uploads.discard(owner, group.id)
                val reply = store.saveGeneratedMedia(owner, group.id, "reply.mp3", "audio/mpeg", replyBytes, "Hello")
                store.publish(owner, group, listOf(AgentMessage(role = MessageRole.TOOL, attachments = listOf(reply))))
                assertEquals(2, count(root, "generated_media_block"))
                if (status != "INTERRUPTED") store.finishRun(owner, group, status, "")
                reply
            }
            ServerStore(root).use { store ->
                if (status == "INTERRUPTED") {
                    // Same recovery entry point the engine takes after reopening the process.
                    val (activeOwner, activeRun) = store.activeRuns().single()
                    store.finishRun(activeOwner, activeRun, status, "")
                }
                assertEquals(status, store.runState(owner, group.id)?.status)
                assertEquals(GroupRunKey(group.groupId, "snapshot"), store.groupKey(owner, group.id))
                assertEquals(listOf(ref.name), store.history(owner, group.journal).first().attachments.map { it.name })
                assertArrayEquals(replyBytes, store.readGeneratedMedia(owner, saved))
                assertEquals(1, count(root, "generated_media_block"))
            }
        }
    }

    private fun count(root: Path, table: String): Int =
        DriverManager.getConnection("jdbc:sqlite:${root.resolve("server.sqlite").toUri().toASCIIString()}").use { db ->
            db.createStatement().use { sql -> sql.executeQuery("SELECT count(*) FROM $table").use { rows ->
                check(rows.next()); rows.getInt(1)
            } }
        }
}
