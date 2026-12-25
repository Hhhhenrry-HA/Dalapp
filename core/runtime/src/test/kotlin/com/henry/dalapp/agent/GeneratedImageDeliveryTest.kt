package com.henry.dalapp.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO

/** Real encoded pixels, not file signatures masquerading as service results. */
internal fun drawingPng(): ByteArray = drawingBytes("png", BufferedImage.TYPE_INT_ARGB)
private fun drawingBytes(format: String, type: Int): ByteArray = ByteArrayOutputStream().use {
    check(ImageIO.write(BufferedImage(3, 2, type), format, it))
    it.toByteArray()
}

class GeneratedImageDeliveryTest {
    private val jpeg = drawingBytes("jpg", BufferedImage.TYPE_INT_RGB)
    private val png = drawingPng()
    private fun ByteArray.b64() = Base64.getEncoder().encodeToString(this)
    private fun json(text: String) = AgentJson.parseToJsonElement(text).jsonObject

    private class Fixture(respond: (Request) -> Pair<Int, String>) {
        val calls = mutableListOf<Request>()
        val stored = mutableListOf<ByteArray>()
        private val client = ImageGenClient(httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calls += request
            val (status, body) = respond(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(body.toResponseBody()).build()
        }.build(), saveImage = { name, mime, bytes ->
            stored += bytes
            MessageAttachment(name = name, mimeType = mime, kind = AttachmentKind.IMAGE, localPath = "", sizeBytes = bytes.size.toLong())
        })
        suspend fun execute(provider: ImageGenProvider, args: String): ToolExecutionResult {
            val config = ImageGenConfig(provider, "https://fixture.invalid", apiKey = "fixture")
            return client.createTool({ config }).execute(AgentJson.parseToJsonElement(args).jsonObject)
        }
    }

    @Test fun geminiKeepsBothOriginalsInOrderAndReportsOnlyFailedFinalParts() = runBlocking {
        val fixture = Fixture { 200 to """{"candidates":[
            {"finishReason":"SAFETY","content":{"parts":[{"inlineData":{"data":"${png.b64()}"}}]}},
            {"finishReason":"STOP","content":{"parts":[
              {"thought":true,"inlineData":{"data":"${png.b64()}"}},
              {"inlineData":{"data":"bad%"}},
              {"inlineData":{"mimeType":"image/png","data":"${jpeg.b64()}"}},
              {"inlineData":{"data":"${png.copyOf(12).b64()}"}},
              {"inline_data":{"data":"${png.b64()}"}}
            ]}}]}""" }
        val result = fixture.execute(ImageGenProvider.GEMINI,
            """{"prompt":"icon","image_size":"8K","output_format":"png","background":"transparent"}""")
        val sent = fixture.calls.single()
        assertTrue(checkNotNull(sent.body).isOneShot())
        assertEquals("fixture", sent.header("x-goog-api-key"))
        assertNull(sent.header("Authorization"))
        val body = json(Buffer().also { checkNotNull(sent.body).writeTo(it) }.readUtf8())
        val config = body.getValue("generationConfig").jsonObject
        assertEquals("8K", config.getValue("imageConfig").jsonObject.getValue("imageSize").jsonPrimitive.content)
        assertEquals("IMAGE_PNG", config.getValue("responseFormat").jsonObject.getValue("image").jsonObject.getValue("mimeType").jsonPrimitive.content)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, result.status)
        assertEquals(listOf("jpg", "png"), result.attachments.map { it.name.substringAfterLast('.') })
        assertEquals(2, fixture.stored.size)
        assertArrayEquals(jpeg, fixture.stored.first())
        assertArrayEquals(png, fixture.stored.last())
        val first = result.attachments.first()
        assertEquals(ImageDeliveryIssue(ImageFileFormat.PNG, missingTransparency = true, unavailable = 2), first.imageIssue)
        assertNull(result.attachments.last().imageIssue)
        val receipt = json(result.contentJson)
        assertEquals(2, receipt.getValue("count").jsonPrimitive.int)
        assertEquals(listOf("image/jpeg", "image/png"), receipt.getValue("mimeTypes").jsonArray.map { it.jsonPrimitive.content })
        val issue = receipt.getValue("issues").jsonArray.single().jsonObject
        assertEquals(first.name, issue.getValue("fileName").jsonPrimitive.content)
        assertTrue(issue.getValue("missingTransparency").jsonPrimitive.boolean)
        assertEquals(2, issue.getValue("unavailable").jsonPrimitive.int)
    }

    @Test fun animationMismatchIsVisibleAndFailedCallsAreNotPublished() = runBlocking {
        val fixture = Fixture { 200 to """{"status":"completed","output":[
            {"type":"image_generation_call","status":"failed","result":"${jpeg.b64()}"},
            {"type":"image_generation_call","status":"completed","result":"${png.b64()}"}]}""" }
        val result = fixture.execute(ImageGenProvider.GPT_RESPONSES, """{"prompt":"icon","output_format":"gif"}""")
        assertEquals(ImageDeliveryIssue(ImageFileFormat.GIF, missingAnimation = true, unavailable = 1), result.attachments.single().imageIssue)
        assertArrayEquals(png, fixture.stored.single())
        assertEquals(1, fixture.calls.size)
    }

    @Test fun openAiUrlFailureAfterAChargeIsNotAnotherGenerationOrAConfirmedRejection() = runBlocking {
        for (hasOriginal in listOf(true, false)) {
            val fixture = Fixture { request ->
                val valid = if (hasOriginal) """{"b64_json":"${jpeg.b64()}"},""" else ""
                if (request.method == "POST") 200 to """{"data":[$valid{"url":"https://example.invalid/output"}]}"""
                else 403 to """{"error":{"message":"secret"}}"""
            }
            val result = fixture.execute(ImageGenProvider.OPENAI, """{"prompt":"icon","output_format":"png"}""")
            assertEquals(listOf("POST", "GET"), fixture.calls.map { it.method })
            assertNull(fixture.calls.last().header("Authorization"))
            assertFalse("secret" in result.contentJson)
            if (hasOriginal) {
                assertEquals(ToolOutcomeStatus.SUCCEEDED, result.status)
                assertArrayEquals(jpeg, fixture.stored.single())
                assertEquals(ImageDeliveryIssue(ImageFileFormat.PNG, unavailable = 1), result.attachments.single().imageIssue)
            } else {
                assertEquals(ToolOutcomeStatus.UNCONFIRMED, result.status)
                assertTrue(fixture.stored.isEmpty())
            }
        }
    }

    @Test fun unsupportedRequestNeverLeavesDeviceAndCorruptResultsAreNotDeliveries() = runBlocking {
        val fixture = Fixture { 200 to """{"candidates":[{"content":{"parts":[
            {"inlineData":{"data":"${"<html>".encodeToByteArray().b64()}"}},
            {"inlineData":{"data":"${jpeg.copyOf(jpeg.size - 1).b64()}"}}
        ]}}]}""" }
        val unsupported = fixture.execute(ImageGenProvider.GEMINI, """{"prompt":"icon","output_format":"webp"}""")
        assertEquals(ToolOutcomeStatus.FAILED, unsupported.status)
        assertTrue(fixture.calls.isEmpty())
        val invalid = fixture.execute(ImageGenProvider.GEMINI, """{"prompt":"icon"}""")
        assertEquals(ToolOutcomeStatus.UNCONFIRMED, invalid.status)
        assertEquals(1, fixture.calls.size)
        assertTrue(invalid.attachments.isEmpty() && fixture.stored.isEmpty())
    }
}
