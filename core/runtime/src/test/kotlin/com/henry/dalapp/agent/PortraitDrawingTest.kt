package com.henry.dalapp.agent

import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Uses a terminating interceptor: all requests are local fixtures and no provider is contacted. */
class PortraitDrawingTest {
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 2)
    private val webp = "RIFF1234WEBPthird".encodeToByteArray()
    private val b64 = Base64.getEncoder()

    @Test fun identityOrderIsTheSameInResponsesAndGemini() = runBlocking {
        for (provider in listOf(ImageGenProvider.GPT_RESPONSES, ImageGenProvider.GEMINI)) {
            val calls = mutableListOf<Request>()
            val fixture = attachment("unused", png)
            val alice1 = attachment("alice-primary", png)
            val alice2 = attachment("alice-profile", jpeg)
            val bob = attachment("bob-primary", webp)
            val config = ImageGenConfig(provider = provider, apiKey = "fixture")
            val request = ImageGenRequest("Alice and Bob at a cafe", maxImages = 1).withPortraits(config, listOf(
                PortraitSubject("Alice", "freckles", listOf(alice1, alice2)),
                PortraitSubject("Bob", "grey hair", listOf(bob)),
            ))
            val client = fixtureClient(calls) {
                if (provider == ImageGenProvider.GPT_RESPONSES) {
                    """{"output":[{"type":"image_generation_call","result":"${b64.encodeToString(png)}"},{"type":"image_generation_call","result":"must not decode"}]}"""
                } else {
                    """{"candidates":[{"content":{"parts":[{"inlineData":{"data":"${b64.encodeToString(png)}"}},{"inlineData":{"data":"must not decode"}}]}}]}"""
                }
            }
            assertEquals(1, client.generate(config, request).attachments.size)
            val wire = objectFrom(calls.single().wire())
            val (prompt, sent) = if (provider == ImageGenProvider.GPT_RESPONSES) {
                assertEquals(1, wire.getValue("max_tool_calls").jsonPrimitive.int)
                val input = wire.getValue("input").jsonArray.single().jsonObject.getValue("content").jsonArray
                input.first().jsonObject.getValue("text").jsonPrimitive.content to input.drop(1).map {
                    it.jsonObject.getValue("image_url").jsonPrimitive.content.substringAfter(";base64,")
                }
            } else {
                val parts = wire.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
                parts.last().jsonObject.getValue("text").jsonPrimitive.content to parts.dropLast(1).map {
                    it.jsonObject.getValue("inlineData").jsonObject.getValue("data").jsonPrimitive.content
                }
            }
            assertEquals(listOf(png, jpeg, webp).map(b64::encodeToString), sent)
            val aliceLine = prompt.lineSequence().single { "freckles" in it }
            val bobLine = prompt.lineSequence().single { "grey hair" in it }
            assertTrue(listOf("Alice", "image 1", "image 2").all { it in aliceLine })
            assertTrue(listOf("Bob", "image 3").all { it in bobLine })
            assertFalse("image 3" in aliceLine || "image 1" in bobLine)
            // Choosing a scene without people doesn't load or implicitly append any saved portraits.
            val scenery = ImageGenRequest("a cafe", referenceFiles = listOf(fixture)).withPortraits(config, emptyList()).resolvePortraits(config)
            assertEquals("a cafe", scenery.prompt)
            assertEquals(listOf(fixture), scenery.references)
        }
    }

    @Test fun openAiUsesOneMultipartEditAndStillUsesJsonForFreshGeneration() = runBlocking {
        val calls = mutableListOf<Request>()
        val client = fixtureClient(calls) { """{"data":[{"b64_json":"${b64.encodeToString(png)}"}]}""" }
        val config = ImageGenConfig(ImageGenProvider.OPENAI, "https://proxy.invalid/tenant%2Fone/v1/images/generations?route=p", "fixture")
        val inputs = listOf(attachment("first", png), attachment("next", jpeg))
        val request = ImageGenRequest("Keep the composition", outputFormat = "png", referenceFiles = inputs)
        client.generate(config, request)
        val edit = calls.single()
        assertEquals("https://proxy.invalid/tenant%2Fone/v1/images/edits?route=p", edit.url.toString())
        assertEquals("Bearer fixture", edit.header("Authorization"))
        val parts = edit.parts()
        assertEquals(listOf("reference-1.png", "reference-2.jpg"), parts.filter { it.name == "image[]" }.map { it.filename })
        assertArrayEquals(png, parts.single { it.filename == "reference-1.png" }.body)
        assertArrayEquals(jpeg, parts.single { it.filename == "reference-2.jpg" }.body)
        assertEquals("1", parts.single { it.name == "n" }.body.decodeToString())
        assertTrue(checkNotNull(edit.body).isOneShot())

        client.generate(config.copy(baseUrl = "https://proxy.invalid/v1/images/edits"), "A new drawing")
        assertEquals(2, calls.size)
        assertEquals("/v1/images/generations", calls.last().url.encodedPath)
        assertEquals(1, objectFrom(calls.last().wire()).getValue("n").jsonPrimitive.int)
    }

    @Test fun novelDirectorsUseOnlyTheMainPortraitAndDoNotRetryPaymentFailures() = runBlocking {
        val calls = mutableListOf<Request>()
        val layouts = mutableListOf<NovelPortraitLayout>()
        val renderer = NovelPortraitRenderer { bytes, layout ->
            assertArrayEquals(jpeg, bytes)
            layouts.add(layout(900, 1600))
            png
        }
        val client = fixtureClient(calls, code = 402, renderer = renderer) { "fixture error" }
        val primary = attachment("primary", jpeg)
        val unused = attachment("extra", png).copy(contentSource = { error("secondary NovelAI reference must not be read") })
        val subject = PortraitSubject("Alice", "freckles", listOf(primary, unused))
        for (model in listOf("nai-diffusion-4-5-curated", "nai-diffusion-5-full-medium")) {
            calls.clear()
            val config = ImageGenConfig(ImageGenProvider.NOVELAI, "https://proxy.invalid/v1", "token", model)
            val request = ImageGenRequest("An illustrated portrait").withPortraits(config, listOf(subject))
            val failure = runCatching { client.generate(config, request) }.exceptionOrNull() as? ImageServiceFailure
            assertEquals(402, failure?.httpStatus)
            val call = calls.single()
            assertTrue(checkNotNull(call.body).isOneShot())
            val streaming = model == "nai-diffusion-5-full-medium"
            val body = if (streaming) {
                assertEquals("/v1/ai/generate-image-stream", call.url.encodedPath)
                val parts = call.parts()
                assertArrayEquals(png, parts.single { it.name == "director_ref_0" }.body)
                objectFrom(parts.single { it.name == "request" }.body)
            } else {
                assertEquals("/v1/ai/generate-image", call.url.encodedPath)
                objectFrom(call.wire())
            }
            val params = body.getValue("parameters").jsonObject
            val cached = params.getValue("director_reference_images_cached").jsonArray.single().jsonObject
            assertNotNull(cached["cache_secret_key"])
            assertEquals(if (streaming) "director_ref_0" else b64.encodeToString(png), cached.getValue("data").jsonPrimitive.content)
            val descriptions = params.getValue("director_reference_descriptions").jsonArray.single().jsonObject
            assertEquals("character", descriptions.getValue("caption").jsonObject.getValue("base_caption").jsonPrimitive.content)
            for ((key, number) in listOf("information_extracted" to 1, "strength_values" to 1, "secondary_strength_values" to 0)) {
                assertEquals(number, params.getValue("director_reference_$key").jsonArray.single().jsonPrimitive.int)
            }
        }
        assertEquals(1024 to 1536, layouts.first().let { it.width to it.height })
        assertTrue(layouts.last().let { it.width % 64 == 0 && it.height % 64 == 0 && it.height > it.width })
    }

    @Test fun portraitCapabilityIsModelSpecificAndDoesNotDropUnauthorizedOrExcessInputs() {
        val gemini = ImageGenConfig(provider = ImageGenProvider.GEMINI, model = "gemini-2.5-flash-image")
        val novel = ImageGenConfig(provider = ImageGenProvider.NOVELAI, model = "nai-diffusion-4-5-full")
        val old = novel.copy(model = "nai-diffusion-4-full")
        val comfly = ImageGenConfig(provider = ImageGenProvider.COMFLY)
        val photo = attachment("primary", png)
        val alice = PortraitSubject("Alice", "freckles", listOf(photo))
        val bob = PortraitSubject("Bob", "grey hair", listOf(photo))
        val scene = ImageGenRequest("At a cafe")
        assertEquals(3, gemini.singlePortraitReferenceLimit)
        assertEquals(4, gemini.copy(model = "gemini-3.1-flash-image-preview").portraitLimit)
        assertEquals(5, gemini.copy(model = "gemini-3-pro-image-preview").portraitLimit)
        assertEquals(1, novel.portraitLimit)
        assertTrue(novel.portraitSurcharge)
        assertEquals(0, old.portraitLimit)
        assertFalse(old.portraitSurcharge)
        assertEquals(0, comfly.portraitLimit)
        for ((config, subjects) in listOf(
            old to listOf(alice), comfly to listOf(alice), novel to listOf(alice, bob),
            gemini to listOf(alice.copy(references = listOf(photo, photo, photo)), bob),
            gemini to listOf(alice, bob.copy(name = "Alice")),
        )) {
            assertTrue(runCatching { scene.withPortraits(config, subjects) }.exceptionOrNull() is IllegalArgumentException)
        }
        val text = scene.withPortraits(comfly, listOf(alice.copy(references = emptyList()))).resolvePortraits(comfly)
        assertTrue("freckles" in text.prompt)
        assertTrue(text.references.isEmpty())
        assertNull(text.novelReference)
    }

    private fun attachment(name: String, bytes: ByteArray) = MessageAttachment(
        name = name, mimeType = "image/test", localPath = "", kind = AttachmentKind.IMAGE,
        sizeBytes = bytes.size.toLong(), contentSource = { bytes },
    )

    private fun fixtureClient(
        calls: MutableList<Request>,
        code: Int = 200,
        renderer: NovelPortraitRenderer? = null,
        response: () -> String,
    ) = ImageGenClient(httpClient = OkHttpClient.Builder().addInterceptor { chain ->
        calls.add(chain.request())
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(code).message("fixture").body(response().toResponseBody()).build()
    }.build(), novelPortraitRenderer = renderer, saveImage = { name, mime, bytes ->
        attachment(name, bytes).copy(mimeType = mime)
    })

    private fun Request.wire() = Buffer().also { checkNotNull(body).writeTo(it) }.readByteArray()
    private fun objectFrom(bytes: ByteArray) = AgentJson.parseToJsonElement(bytes.decodeToString()).jsonObject
    private data class Part(val name: String, val filename: String?, val body: ByteArray)

    private fun Request.parts(): List<Part> {
        val boundary = checkNotNull(body?.contentType()?.parameter("boundary"))
        val encoding = Charsets.ISO_8859_1
        return wire().toString(encoding).split("--$boundary\r\n").drop(1).map { part ->
            val headers = part.substringBefore("\r\n\r\n")
            val name = headers.substringAfter("name=\"").substringBefore('"')
            val filename = headers.substringAfter("filename=\"", "").substringBefore('"').ifEmpty { null }
            val data = part.substringAfter("\r\n\r\n").removeSuffix("--$boundary--\r\n").removeSuffix("\r\n")
            Part(name, filename, data.toByteArray(encoding))
        }
    }
}
