package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextTokensTest {
    private val chat = ModelPreset(name = "Test", model = "gpt-4o")
    private val user = AgentMessage(role = MessageRole.USER, content = "Continue")
    private val argument = ToolCall("call", "read", "{}")
    private val receipt = AgentMessage(role = MessageRole.TOOL, toolCallId = argument.id, toolName = argument.name, content = "{}")
    private val large = "界".repeat(12_000)

    @Test fun `counts UTF-8 and serialized JSON overhead without dropping long input`() {
        val value = "界😀\n\"\\".repeat(10_000)
        val entry = user.copy(content = value)
        val wire = "[{\"role\":\"user\",\"content\":${JsonPrimitive(value)}}]"
        val expected = (wire.toByteArray(Charsets.UTF_8).size * 100 + 334) / 335
        assertEquals(expected, ContextTokens.estimate(request(chat, entry)))
        assertEquals(expected, ContextTokens.messageCost(entry, chat))
    }

    @Test fun `counts system and supported definitions including schemas`() {
        val base = request(chat, user)
        val tool = ToolDefinition("read", "Read text", JsonObject(mapOf("description" to JsonPrimitive(large))))
        val withPrompt = base.copy(systemPrompt = large)
        assertTrue(ContextTokens.estimate(withPrompt) - ContextTokens.estimate(base) > 10_000)
        assertTrue(ContextTokens.estimate(withPrompt.copy(tools = listOf(tool))) - ContextTokens.estimate(withPrompt) > 10_000)
        val disabled = withPrompt.copy(preset = chat.copy(supportsTools = false))
        assertEquals(ContextTokens.estimate(disabled), ContextTokens.estimate(disabled.copy(tools = listOf(tool))))
    }

    @Test fun `projects checkpoints and notices and excludes local reasoning and usage`() {
        val checkpoint = AgentMessage(role = MessageRole.CHECKPOINT, content = "Earlier summary", compaction = CompactionRecord(100, 40, 1))
        val notice = AgentMessage(role = MessageRole.NOTICE, content = large)
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, content = "Answer")
        val expected = ContextTokens.estimate(request(chat, user.copy(content = "archived"), checkpoint, user, assistant))
        val actual = ContextTokens.estimate(request(chat, user.copy(content = large), checkpoint, notice, user, assistant.copy(
            thoughts = listOf(ThoughtBlock(text = large)), usage = TokenUsage(promptTokens = Int.MAX_VALUE), translation = large,
        )))
        assertEquals(expected, actual)
    }

    @Test fun `counts matched call arguments and receipts even with definitions disabled`() {
        val model = chat.copy(supportsTools = false)
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(argument))
        val result = receipt.copy(content = large)
        val base = ContextTokens.estimate(request(model, user, assistant, receipt))
        assertTrue(ContextTokens.estimate(request(model, user, assistant, result)) - base > 10_000)
        val biggerArgs = assistant.copy(toolCalls = listOf(argument.copy(argumentsJson = "{\"text\":\"$large\"}")))
        assertTrue(ContextTokens.estimate(request(model, user, biggerArgs, receipt)) - base > 10_000)
        assertTrue(ContextTokens.messageCost(result, model) - ContextTokens.messageCost(receipt, model) > 10_000)
        assertEquals(ContextTokens.estimate(request(model, user)), ContextTokens.estimate(request(model, user, result)))
    }

    @Test fun `counts matching native replay once across native protocols`() {
        val replays = listOf(
            ProviderType.OPENAI_RESPONSES to """{"openAIResponseOutput":[{"type":"reasoning","encrypted_content":"$large"},{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Answer"}]}]}""",
            ProviderType.ANTHROPIC to """{"anthropicContent":[{"type":"thinking","thinking":"$large","signature":"opaque"},{"type":"text","text":"Answer"}]}""",
            ProviderType.GOOGLE to """{"googleContent":{"role":"model","parts":[{"text":"$large","thought":true},{"text":"Answer","thoughtSignature":"opaque"}]}}""",
            ProviderType.GOOGLE_VERTEX to """{"googleContent":{"role":"model","parts":[{"text":"Answer","thoughtSignature":"$large"}]}}""",
        )
        for ((provider, payload) in replays) {
            val preset = chat.copy(provider = provider)
            val assistant = AgentMessage(role = MessageRole.ASSISTANT, content = "Answer", modelName = preset.model, providerPayloadJson = payload)
            val baseline = ContextTokens.estimate(request(preset, user, assistant.copy(providerPayloadJson = null)))
            val nativeCost = ContextTokens.estimate(request(preset, user, assistant))
            assertTrue(provider.name, nativeCost - baseline in 10_000..11_000)
            assertEquals(provider.name, nativeCost, ContextTokens.estimate(request(preset, user, assistant.copy(
                content = large, thoughts = listOf(ThoughtBlock(text = large)),
            ))))
            assertEquals(ContextTokens.messageCost(assistant.copy(providerPayloadJson = null), chat), ContextTokens.messageCost(assistant, chat))
        }
    }

    @Test fun `OpenAI compatible native reasoning follows active batch and provider history policy`() {
        val native = """{"openaiCompatibleMessage":{"role":"assistant","content":"Answer","reasoning_content":"$large","tool_calls":[{"id":"call","type":"function","function":{"name":"read","arguments":"{}"}}]}}"""
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, content = "Answer", toolCalls = listOf(argument), providerPayloadJson = native)
        val current = request(chat, user, assistant, receipt)
        val baseline = request(chat, user, assistant.copy(providerPayloadJson = null), receipt)
        assertTrue(ContextTokens.estimate(current) - ContextTokens.estimate(baseline) > 10_000)
        assertEquals(ContextTokens.estimate(baseline.copy(messages = baseline.messages + user)), ContextTokens.estimate(current.copy(messages = current.messages + user)))
        val deepSeek = current.copy(preset = chat.copy(model = "deepseek-reasoner"), messages = current.messages + user)
        val tool = ToolDefinition("read", "Read", JsonObject(emptyMap()))
        val thinking = deepSeek.copy(tools = listOf(tool), reasoningLevel = ReasoningLevel.HIGH)
        assertTrue(ContextTokens.estimate(thinking) - ContextTokens.estimate(thinking.copy(reasoningLevel = ReasoningLevel.OFF)) > 10_000)
    }

    @Test fun `prices visible image and document metadata without accessing private paths`() {
        val image = MessageAttachment(name = "picture.png", mimeType = "image/png", localPath = "/missing/private/image",
            sizeBytes = 1, kind = AttachmentKind.IMAGE)
        val doc = MessageAttachment(name = "notes.txt", mimeType = "text/plain", localPath = "/missing/private/doc", kind = AttachmentKind.TEXT_DOCUMENT, sizeBytes = 60_000)
        val base = ContextTokens.messageCost(user, chat)
        val withImage = user.copy(attachments = listOf(image))
        assertEquals(1_600, ContextTokens.messageCost(withImage, chat) - base)
        assertTrue(ContextTokens.messageCost(withImage, chat.copy(supportsVision = false)) - base in 1..100)
        val withDoc = user.copy(attachments = listOf(doc))
        val docCost = ContextTokens.messageCost(withDoc, chat)
        assertTrue(docCost - base > 17_000)
        assertEquals(docCost, ContextTokens.messageCost(withDoc.copy(attachments = listOf(doc.copy(localPath = large))), chat))
        val imageReceipt = receipt.copy(attachments = listOf(image, doc))
        assertTrue(ContextTokens.messageCost(imageReceipt, chat) - ContextTokens.messageCost(receipt, chat) in 1_600..1_650)
        val textOnly = chat.copy(supportsVision = false)
        assertEquals(ContextTokens.messageCost(receipt, textOnly), ContextTokens.messageCost(imageReceipt, textOnly))
    }

    @Test fun `prices only successful attached workspace reads for a vision request`() {
        val call = argument.copy(name = READ_IMAGE_TOOL_NAME)
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))
        val attachment = MessageAttachment(name = "snap.png", mimeType = "image/png", localPath = "/private/attachment",
            sizeBytes = 1, kind = AttachmentKind.IMAGE)
        val result = receipt.copy(toolName = call.name, toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(attachment))
        for (provider in ProviderType.entries) {
            val vision = chat.copy(provider = provider)
            val base = request(vision, user, assistant, result.copy(attachments = emptyList()))
            val withImage = request(vision, user, assistant, result)
            assertTrue(provider.name, ContextTokens.estimate(withImage) - ContextTokens.estimate(base) in 1_600..1_650)
            val text = vision.copy(supportsVision = false)
            assertEquals(ContextTokens.estimate(base.copy(preset = text)), ContextTokens.estimate(withImage.copy(preset = text)))
            val failed = result.copy(toolStatus = ToolOutcomeStatus.FAILED)
            assertEquals(ContextTokens.estimate(request(vision, user, assistant, failed.copy(attachments = emptyList()))),
                ContextTokens.estimate(request(vision, user, assistant, failed)))
            assertEquals(ContextTokens.estimate(request(vision, user)), ContextTokens.estimate(request(vision, user, result)))
        }
    }

    @Test fun `saturates large attachment totals instead of wrapping`() {
        val attachment = MessageAttachment(name = "document.txt", mimeType = "text/plain", localPath = "/unused", kind = AttachmentKind.TEXT_DOCUMENT, sizeBytes = Long.MAX_VALUE)
        val message = user.copy(attachments = List(40_000) { attachment })
        assertEquals(Int.MAX_VALUE, ContextTokens.messageCost(message, chat))
        assertEquals(Int.MAX_VALUE, ContextTokens.estimate(request(chat, message)))
    }

    private fun request(preset: ModelPreset, vararg messages: AgentMessage) = LlmChatRequest(preset, "", messages.toList())
}
