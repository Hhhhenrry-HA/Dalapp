package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64

/** 保护各供应商的多模态请求协议形状与网页正文提取。 */
class MultimodalAndWebContractTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val imageBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)

    private fun request(provider: ProviderType): LlmChatRequest {
        val img = tmp.newFile("pic.png").apply { writeBytes(imageBytes) }
        val doc = tmp.newFile("notes.md").apply { writeText("# Title\nsecret-token-42") }
        val msg = AgentMessage(
            role = MessageRole.USER,
            content = "look",
            attachments = listOf(
                MessageAttachment(name = "pic.png", mimeType = "image/png", localPath = img.absolutePath, kind = AttachmentKind.IMAGE),
                MessageAttachment(name = "notes.md", mimeType = "text/markdown", localPath = doc.absolutePath, kind = AttachmentKind.TEXT_DOCUMENT),
            ),
        )
        val preset = ModelPreset(name = "p", provider = provider, baseUrl = "https://example.com", apiKey = "k", model = "m")
        return LlmChatRequest(preset = preset, systemPrompt = "sys", messages = listOf(msg))
    }

    private val b64 = Base64.getEncoder().encodeToString(imageBytes)

    private fun userContent(body: JsonObject, listKey: String): List<JsonObject> =
        body[listKey]!!.jsonArray.map { it.jsonObject }.last { it["role"]?.jsonPrimitive?.content == "user" }
            .let { (it["content"] ?: it["parts"])!!.jsonArray.map { p -> p.jsonObject } }

    @Test
    fun openAiChatSendsImageAsDataUrlAndInlinesTextDocument() {
        val parts = userContent(DirectLlmClient().buildOpenAiCompatibleBody(request(ProviderType.OPENAI_COMPATIBLE)), "messages")
        val text = parts.single { it["type"]!!.jsonPrimitive.content == "text" }["text"]!!.jsonPrimitive.content
        assertTrue(text.contains("secret-token-42"))
        val url = parts.single { it["type"]!!.jsonPrimitive.content == "image_url" }["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
        assertEquals("data:image/png;base64,$b64", url)
    }

    @Test
    fun anthropicSendsBase64ImageSource() {
        val parts = userContent(DirectLlmClient().buildAnthropicBody(request(ProviderType.ANTHROPIC)), "messages")
        val source = parts.single { it["type"]!!.jsonPrimitive.content == "image" }["source"]!!.jsonObject
        assertEquals("base64", source["type"]!!.jsonPrimitive.content)
        assertEquals("image/png", source["media_type"]!!.jsonPrimitive.content)
        assertEquals(b64, source["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun geminiSendsInlineData() {
        val parts = userContent(DirectLlmClient().buildGoogleBody(request(ProviderType.GOOGLE)), "contents")
        val inline = parts.single { it.containsKey("inlineData") }["inlineData"]!!.jsonObject
        assertEquals("image/png", inline["mimeType"]!!.jsonPrimitive.content)
        assertEquals(b64, inline["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun responsesApiSendsInputImage() {
        val parts = userContent(DirectLlmClient().buildOpenAiResponsesBody(request(ProviderType.OPENAI_RESPONSES)), "input")
        val img = parts.single { it["type"]!!.jsonPrimitive.content == "input_image" }
        assertEquals("data:image/png;base64,$b64", img["image_url"]!!.jsonPrimitive.content)
    }

    @Test(expected = IllegalStateException::class)
    fun missingAttachmentFileFailsInsteadOfSilentlyDroppingIt() {
        val req = request(ProviderType.OPENAI_COMPATIBLE)
        req.messages.single().attachments.forEach { java.io.File(it.localPath).delete() }
        DirectLlmClient().buildOpenAiCompatibleBody(req)
    }

    @Test
    fun htmlExtractionDropsScriptsAndDecodesEntitiesOnce() {
        val html = """
            <html><head><style>.x{}</style><script>alert(1)</script></head>
            <body><h1>Hello</h1><p>a &amp;lt; b &amp; c</p></body></html>
        """.trimIndent()
        val text = WebToolsClient.extractReadableTextFromHtml(html)
        assertTrue(text.contains("Hello"))
        assertTrue(text.contains("a &lt; b & c"))
        assertFalse(text.contains("alert"))
    }
}
