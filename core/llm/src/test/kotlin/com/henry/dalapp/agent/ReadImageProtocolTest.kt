package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

/** Tests the actual outbound JSON for a complete batch, rather than checking a base64 substring anywhere in it. */
class ReadImageProtocolTest {
    @get:Rule val tmp = TemporaryFolder()

    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a7IkAAAAASUVORK5CYII="
    private val imageCall = ToolCall("local-image", READ_IMAGE_TOOL_NAME, "{}", "wire-image")
    private val otherCall = ToolCall("local-other", "list_dir", "{}", "wire-other")
    private val user = AgentMessage(role = MessageRole.USER, content = "Inspect the workspace")
    private val assistant = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(imageCall, otherCall))
    private val other = AgentMessage(role = MessageRole.TOOL, toolCallId = otherCall.id, content = "{}", toolStatus = ToolOutcomeStatus.SUCCEEDED)

    @Test fun `workspace image is sent after all tool results and replayed with its own batch`() {
        val source = tmp.newFile().apply { writeBytes(Base64.getDecoder().decode(png)) }
        val read = receipt(MessageAttachment(name = "shot.png", mimeType = "image/png", localPath = source.path,
            kind = AttachmentKind.IMAGE, sizeBytes = source.length()))
        val followUp = user.copy(id = "follow-up", content = "And the earlier image?")
        for (provider in ProviderType.entries) {
            // This is the second request of the active tool loop.
            assertEquals(provider.name, expected(png), wireParts(provider, listOf(user, assistant, read, other)))
            // An interrupted sibling still has its own paired result before any image.
            assertEquals(provider.name, expected(png), wireParts(provider, listOf(user, assistant, read)))
            // Later requests replay the correct image only once, even if a provider reuses the same call IDs.
            val secondCalls = assistant.copy(id = "second-batch")
            assertEquals(provider.name, expected(png) + expected(), wireParts(provider, listOf(user, assistant, read, other,
                followUp, secondCalls, read.copy(id = "second-image", attachments = emptyList()), other.copy(id = "second-other"))))
        }
    }

    @Test fun `deleted and oversized snapshots keep paired receipts without sending misleading or invalid image blocks`() {
        val source = tmp.newFile().apply { writeBytes(Base64.getDecoder().decode(png)) }
        val read = receipt(MessageAttachment(name = "shot.png", mimeType = "image/png", localPath = source.path,
            kind = AttachmentKind.IMAGE, sizeBytes = source.length()))
        val messages = listOf(user, assistant, read, other)
        assertTrue(source.delete())
        for (provider in ProviderType.entries) {
            assertEquals(provider.name, expected() + Wire.Note("shot.png"), wireParts(provider, messages))
            assertEquals(provider.name, expected(), wireParts(provider, messages, vision = false))
        }
        java.io.RandomAccessFile(source, "rw").use { it.setLength(MessageAttachment.MAX_BYTES + 1) }
        for (provider in ProviderType.entries) {
            assertEquals(provider.name, expected() + Wire.Note("shot.png"), wireParts(provider, messages))
            assertEquals(provider.name, expected(), wireParts(provider,
                listOf(user, assistant, read.copy(toolStatus = ToolOutcomeStatus.FAILED), other)))
        }
    }

    @Test fun `hosted snapshots are optional across protocols but required input and interruptions still fail`() {
        val bytes = Base64.getDecoder().decode(png)
        val hosted = MessageAttachment(name = "shot.png", mimeType = "image/png", localPath = "",
            kind = AttachmentKind.IMAGE, sizeBytes = bytes.size.toLong(), contentSource = { bytes })
        val missing = hosted.copy(contentSource = { throw java.io.IOException() })
        for (tool in listOf(READ_IMAGE_TOOL_NAME, READ_OFFICE_TOOL_NAME)) {
            val batch = assistant.copy(toolCalls = listOf(imageCall.copy(name = tool), otherCall))
            fun rows(image: MessageAttachment) = listOf(user, batch, receipt(image).copy(toolName = tool), other)
            for (provider in ProviderType.entries) {
                assertEquals(expected(png), wireParts(provider, rows(hosted)))
                assertEquals(expected() + Wire.Note(hosted.name), wireParts(provider, rows(missing)))
                assertEquals(expected(), wireParts(provider, rows(hosted.copy(contentSource = { error("unexpected read") })), vision = false))
            }
            val interrupted = hosted.copy(contentSource = { throw java.io.InterruptedIOException() })
            org.junit.Assert.assertThrows(java.io.InterruptedIOException::class.java) {
                RequestImages(rows(interrupted), true).toolImages(2, 3)
            }
        }
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            RequestImages(listOf(user.copy(attachments = listOf(missing))), true).userImages(0).single().encode()
        }
    }

    @Test fun `group media overflow preserves user input and newest generated image without reading omitted bytes`() {
        val file = tmp.newFile().apply { writeBytes(byteArrayOf(42)) }
        val image = MessageAttachment(name = "new.png", mimeType = "image/png", localPath = file.path, kind = AttachmentKind.IMAGE)
        val peer = user.copy(attachments = listOf(image.copy(name = "peer.png")), optionalImages = true)
        val tool = other.copy(attachments = listOf(image), optionalImages = true)
        val plan = RequestImages(listOf(peer, tool, user.copy(attachments = listOf(image))), true, maxBase64Bytes = 8)
        assertTrue(plan.userImages(0).isEmpty())
        assertTrue(plan.userText(0).contains("peer.png"))
        assertEquals("Kg==", plan.toolImages(1, 2).single().encoded?.base64)
        assertEquals("Kg==", plan.userImages(2).single().encode().base64)
    }

    @Test fun `budget covers the whole request including padding repeated files and user attachments`() {
        val file = tmp.newFile().apply { writeBytes(byteArrayOf(42)) }
        val image = MessageAttachment(name = "shot.png", mimeType = "image/png", localPath = file.path, kind = AttachmentKind.IMAGE)
        val tools = listOf(assistant, receipt(image), other)
        val history = HistoryProjector.projectForModel(tools + user.copy(attachments = listOf(image)) + tools)
        // Three occurrences of one single-byte file require 12 bytes, not 4. Keep the user
        // attachment and the newest read, without losing the older batch's omission note.
        val plan = RequestImages(history, true, maxBase64Bytes = 8)
        assertEquals(null, plan.toolImages(1, 3).single().encoded)
        assertEquals("Kg==", plan.userImages(3).single().encode().base64)
        assertEquals("Kg==", plan.toolImages(5, 7).single().encoded?.base64)
        org.junit.Assert.assertThrows(ModelInputTooLarge::class.java) { RequestImages(history, true, maxBase64Bytes = 3) }
        file.appendBytes(byteArrayOf(7))
        org.junit.Assert.assertThrows(ModelInputTooLarge::class.java) { plan.toolImages(5, 7) }
    }

    @Test fun `adapters skip an older snapshot before allocating its payload and preserve both batches`() {
        val large = tmp.newFile().apply { java.io.RandomAccessFile(this, "rw").use { it.setLength(MessageAttachment.MAX_BYTES) } }
        val small = tmp.newFile().apply { writeBytes(Base64.getDecoder().decode(png)) }
        // Deliberately stale metadata: the byte budget must use the file being sent.
        val image = MessageAttachment(name = "shot.png", mimeType = "image/png", localPath = large.path, kind = AttachmentKind.IMAGE, sizeBytes = 1)
        for (tool in listOf(READ_IMAGE_TOOL_NAME, BROWSER_CAPTURE_TOOL_NAME, READ_OFFICE_TOOL_NAME)) {
            val batch = assistant.copy(toolCalls = listOf(imageCall.copy(name = tool), otherCall))
            val history = listOf(user, batch, receipt(image), other, user.copy(id = "follow-up"),
                batch.copy(id = "second"), receipt(image.copy(localPath = small.path)), other.copy(id = "other-2"))
            val sent = expected() + Wire.Note("shot.png") + expected(png)
            for (provider in ProviderType.entries) {
                assertEquals("${provider.name}: $tool", sent, wireParts(provider, history))
            }
        }
        assertEquals(MessageAttachment.MAX_BYTES, large.length())
        assertEquals(png, Base64.getEncoder().encodeToString(small.readBytes()))
    }

    @Test fun `user image takes precedence over a screenshot without reading the omitted original`() {
        val source = tmp.newFile().apply { writeBytes(byteArrayOf(42)) }
        val userImage = MessageAttachment(name = "user.png", mimeType = "image/png", localPath = source.path,
            kind = AttachmentKind.IMAGE)
        val original = userImage.copy(name = "shot.png", sizeBytes = 1,
            contentSource = { error("The omitted screenshot must not be read") })
        val capture = receipt(original).copy(toolName = BROWSER_CAPTURE_TOOL_NAME)
        val plan = RequestImages(listOf(user.copy(attachments = listOf(userImage)), capture), true, maxBase64Bytes = 4)
        assertEquals("Kg==", plan.userImages(0).single().encode().base64)
        assertEquals(null, plan.toolImages(1, 2).single().encoded)
        assertEquals(listOf(original), capture.attachments)
    }

    @Test fun `assistant media replay keeps authorship order and one transcript on every protocol`() {
        val image = MessageAttachment(name = "private/photo.png", mimeType = "image/png", localPath = "unused",
            kind = AttachmentKind.IMAGE, sizeBytes = 1, contentSource = { byteArrayOf(42) })
        val voice = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "unused-voice",
            transcript = "the egg burned", contentSource = { error("Only the transcript is needed") })
        val before = "Look here"
        val after = "That's why"
        val mixed = AgentMessage(role = MessageRole.ASSISTANT, attachments = listOf(image, voice),
            content = before + ReplyLayout.SEPARATOR + after, expression = ReplyLayout(listOf(
                ReplyPart(ReplyKind.TEXT, before.length), ReplyPart(ReplyKind.IMAGE), ReplyPart(ReplyKind.VOICE),
                ReplyPart(ReplyKind.TEXT, after.length),
            )))
        val pureImage = AgentMessage(role = MessageRole.ASSISTANT, attachments = listOf(image))
        val pureVoice = AgentMessage(role = MessageRole.ASSISTANT, attachments = listOf(voice))
        val followUp = user.copy(id = "follow-up", content = "Which picture was that?")
        for (provider in ProviderType.entries) {
            val preset = ModelPreset(name = "Test", provider = provider, model = "test-model", supportsVision = true)
            for (record in listOf(pureImage, pureVoice, mixed)) {
                val request = LlmChatRequest(preset, "", listOf(user, record, followUp))
                val openAi = provider == ProviderType.OPENAI_COMPATIBLE || provider == ProviderType.OPENAI_RESPONSES
                val google = provider == ProviderType.GOOGLE || provider == ProviderType.GOOGLE_VERTEX
                val key = when {
                    google -> "contents"
                    provider == ProviderType.OPENAI_RESPONSES -> "input"
                    else -> "messages"
                }
                fun imageData(part: JsonObject): String? = when (provider) {
                    ProviderType.OPENAI_COMPATIBLE -> part["image_url"].obj()?.get("url").str()?.substringAfter(";base64,")
                    ProviderType.OPENAI_RESPONSES -> part["image_url"].str()?.substringAfter(";base64,")
                    ProviderType.ANTHROPIC -> part["source"].obj()?.get("data").str()
                    ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> part["inlineData"].obj()?.get("data").str()
                }
                for (vision in listOf(false, true)) {
                    val active = request.copy(preset = preset.copy(supportsVision = vision))
                    val body = DirectLlmClient.adapterFor(provider).buildBody(active)
                    val rows = body.getValue(key).arr().orEmpty().map { requireNotNull(it.obj()) }
                    val hasImage = vision && record !== pureVoice
                    assertEquals(if (hasImage && openAi) listOf("user", "assistant", "user", "user")
                        else listOf("user", if (google) "model" else "assistant", "user"), rows.map { it["role"].str() })
                    fun parts(row: JsonObject) = row[if (google) "parts" else "content"].arr().orEmpty().mapNotNull { it.obj() }
                    val reply = rows[1]
                    val spoken = reply["content"].str() ?: parts(reply).first()["text"].str().orEmpty()
                    assertEquals(record.expressionText(), spoken)
                    assertEquals(if (record === pureImage) 0 else 1,
                        rows.sumOf { row -> (listOfNotNull(row["content"].str()) + parts(row).mapNotNull { it["text"].str() })
                            .sumOf { Regex(voice.transcript).findAll(it).count() } })
                    assertEquals(if (hasImage) listOf("Kg==") else emptyList<String>(), rows.flatMap { parts(it).mapNotNull(::imageData) })
                    if (hasImage && openAi) assertEquals(ImageReplayPlan.ASSISTANT_IMAGES_HEADER, parts(rows[2]).first()["text"].str())
                    assertTrue(!body.toString().contains("private/photo.png"))
                }
                val imageCharge = ContextTokens.estimate(request) - ContextTokens.estimate(request.copy(preset = preset.copy(supportsVision = false)))
                if (record === pureVoice) assertEquals(0, imageCharge) else assertTrue(imageCharge in 1_600..1_750)
            }
        }
    }

    @Test fun `assistant images use leftover budget and omitted bytes are never read`() {
        val image = MessageAttachment(name = "old.png", mimeType = "image/png", localPath = "unused",
            kind = AttachmentKind.IMAGE, sizeBytes = 1, contentSource = { error("The omitted image must not be read") })
        val old = AgentMessage(role = MessageRole.ASSISTANT, attachments = listOf(image))
        val newer = old.copy(id = "newer", attachments = listOf(image.copy(name = "new.png", contentSource = { byteArrayOf(7) })))
        val withUserImage = user.copy(attachments = listOf(image.copy(name = "upload.png", contentSource = { byteArrayOf(42) })))
        val history = HistoryProjector.projectForModel(listOf(old, newer, withUserImage))
        assertEquals(listOf(old.id, newer.id, withUserImage.id), history.map { it.id })
        val plan = RequestImages(history, true, maxBase64Bytes = 8)
        assertTrue(plan.assistant(0).images.isEmpty())
        assertTrue(plan.assistant(0).text.rebuilt.contains(ImageReplayPlan.Omission.TOO_LARGE.text(image.name)))
        assertEquals("Bw==", plan.assistant(1).images.single().second.base64)
        assertEquals("Kg==", plan.userImages(2).single().encode().base64)
        assertEquals(listOf(false, true, true), ImageReplayPlan.select(history, true, 8).map { it.single().included })
    }

    private fun receipt(image: MessageAttachment) = AgentMessage(role = MessageRole.TOOL, toolCallId = imageCall.id,
        content = "{}", toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(image))

    private fun expected(image: String? = null): List<Wire> = buildList {
        add(Wire.Result("wire-image"))
        add(Wire.Result("wire-other"))
        image?.let { add(Wire.Image("image/png", it)) }
    }

    private sealed interface Wire {
        data class Result(val id: String) : Wire
        data class Image(val mime: String, val data: String) : Wire
        data class Note(val filename: String) : Wire
    }

    private fun wireParts(provider: ProviderType, messages: List<AgentMessage>, vision: Boolean = true): List<Wire> {
        val preset = ModelPreset(name = "Test", provider = provider, model = "test-model", supportsVision = vision)
        val body = DirectLlmClient.adapterFor(provider).buildBody(LlmChatRequest(preset, "", messages))
        return buildList {
            fun dataUrl(url: String) = Wire.Image(url.substringAfter("data:").substringBefore(";base64,"), url.substringAfter(";base64,"))
            fun note(part: JsonObject) {
                if (part["text"].str()?.startsWith("shot.png:") == true) add(Wire.Note("shot.png"))
            }
            val key = when (provider) {
                ProviderType.OPENAI_RESPONSES -> "input"
                ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> "contents"
                else -> "messages"
            }
            for (row in body.getValue(key).arr().orEmpty().map { requireNotNull(it.obj()) }) {
                when (provider) {
                    ProviderType.OPENAI_COMPATIBLE -> {
                        if (row["role"].str() == "tool") add(Wire.Result(requireNotNull(row["tool_call_id"].str())))
                        if (row["role"].str() != "user") continue
                        for (part in row["content"].arr().orEmpty().map { requireNotNull(it.obj()) }) {
                            if (part["type"].str() == "image_url") add(dataUrl(requireNotNull(part["image_url"].obj()?.get("url").str()))) else note(part)
                        }
                    }
                    ProviderType.OPENAI_RESPONSES -> {
                        if (row["type"].str() == "function_call_output") add(Wire.Result(requireNotNull(row["call_id"].str())))
                        if (row["role"].str() != "user") continue
                        for (part in row["content"].arr().orEmpty().map { requireNotNull(it.obj()) }) {
                            if (part["type"].str() == "input_image") add(dataUrl(requireNotNull(part["image_url"].str()))) else note(part)
                        }
                    }
                    ProviderType.ANTHROPIC -> {
                        if (row["role"].str() != "user") continue
                        for (part in row["content"].arr().orEmpty().map { requireNotNull(it.obj()) }) when (part["type"].str()) {
                            "tool_result" -> add(Wire.Result(requireNotNull(part["tool_use_id"].str())))
                            "image" -> {
                                val source = requireNotNull(part["source"].obj())
                                assertEquals("base64", source["type"].str())
                                add(Wire.Image(requireNotNull(source["media_type"].str()), requireNotNull(source["data"].str())))
                            }
                            else -> note(part)
                        }
                    }
                    ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> {
                        if (row["role"].str() != "user") continue
                        for (part in row["parts"].arr().orEmpty().map { requireNotNull(it.obj()) }) {
                            val response = part["functionResponse"].obj()
                            val image = part["inlineData"].obj()
                            when {
                                response != null -> add(Wire.Result(requireNotNull(response["id"].str())))
                                image != null -> add(Wire.Image(requireNotNull(image["mimeType"].str()), requireNotNull(image["data"].str())))
                                else -> note(part)
                            }
                        }
                    }
                }
            }
        }
    }
}
