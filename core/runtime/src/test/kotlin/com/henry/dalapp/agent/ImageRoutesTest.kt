package com.henry.dalapp.agent

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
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
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageRoutesTest {
    private val root = "https://proxy.invalid/tenant%2Fone/route"
    private val query = "?route=a%2Fb&route=c+z"
    private val novel = ImageGenConfig().selectProvider(ImageGenProvider.NOVELAI)

    @Test fun delegatedToolsOmitImageInputsAndNeverRetryAnUnconfirmedSubmission() = runBlocking {
        var calls = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            if (calls == 1) throw java.net.SocketTimeoutException()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(403).message("Forbidden").body("".toResponseBody()).build()
        }.build()
        val config = ImageGenConfig(ImageGenProvider.GPT_RESPONSES, apiKey = "fixture")
        val client = ImageGenClient(httpClient = http, saveImage = { _, _, _ -> error("unexpected image") })
        val tool = client.createTool({ config })
        val private = client.createTool({ config }) { emptyList() }
        val keys = setOf("reference_names", "use_recent_images")
        assertTrue(tool.definition.parametersSchema.getValue("properties").jsonObject.keys.intersect(keys).isEmpty())
        assertTrue(private.definition.parametersSchema.getValue("properties").jsonObject.keys.containsAll(keys))
        fun arguments(text: String) = AgentJson.parseToJsonElement(text).jsonObject
        assertTrue(runCatching { tool.execute(arguments("""{"prompt":"x","use_recent_images":1}""")) }.isFailure)
        assertEquals(0, calls)
        val args = arguments("""{"prompt":"x"}""")
        assertEquals(ToolOutcomeStatus.UNCONFIRMED, tool.execute(args).status)
        assertEquals(1, calls)
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(args).status)
        assertEquals(2, calls)
    }

    @Test fun novelProxyPrefixAndFullRoutesSendOneAuthorizedRequestPerDraw() = runBlocking {
        val calls = mutableListOf<Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            calls.add(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(404).message("Not Found").body("private server message".toResponseBody()).build()
        }.build()
        val client = ImageGenClient(httpClient = http, saveImage = { _, _, _ -> error("unexpected image") })
        for (model in listOf("nai-diffusion-5-full", "nai-diffusion-4-5-full", "nai-diffusion-3")) {
            val v5 = model == "nai-diffusion-5-full"
            val expected = if (v5) "/ai/generate-image-stream" else "/ai/generate-image"
            for (suffix in listOf("", "///", "/ai/generate-image", "/ai/generate-image-stream/")) {
                calls.clear()
                val config = novel.copy(model = model, baseUrl = "$root$suffix$query#local", apiKey = " fixture ")
                val error = runCatching { client.generate(config, "test") }.exceptionOrNull()
                assertTrue(error is ImageServiceFailure)
                val sent = calls.single()
                assertEquals("$root$expected$query", sent.url.toString())
                assertEquals("Bearer fixture", sent.header("Authorization"))
                val body = checkNotNull(sent.body)
                assertTrue(body.isOneShot())
                assertEquals(if (v5) "multipart" else "application", body.contentType()!!.type)
                val wire = Buffer().also { body.writeTo(it) }.readUtf8()
                if (v5) assertTrue(wire.contains("name=\"request\"")) else {
                    val params = AgentJson.parseToJsonElement(wire).jsonObject.getValue("parameters").jsonObject
                    assertFalse("stream" in params)
                    assertEquals(if (model == "nai-diffusion-3") null else 3, params["params_version"]?.jsonPrimitive?.int)
                }
            }
        }
    }

    @Test fun novelDefaultMediumAndZipResponse() {
        assertEquals("https://image.novelai.net/ai/generate-image-stream", novel.copy(baseUrl = " ").generationUrl().toString())
        val medium = novel.copy(model = "nai-diffusion-5-full-medium")
        val params = ImageGenClient.buildNovelAiBody(medium, ImageGenRequest("test", steps = 40, sampler = "k_euler"), 1L)
            .getValue("parameters").jsonObject
        assertEquals(14, params.getValue("steps").jsonPrimitive.int)
        assertEquals("k_euler_ancestral", params.getValue("sampler").jsonPrimitive.content)
        val bytes = byteArrayOf(1, 2, 3, 4)
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            zip.putNextEntry(ZipEntry("metadata.json"))
            zip.write("{}".toByteArray())
            zip.putNextEntry(ZipEntry("result.png"))
            zip.write(bytes)
        }
        assertArrayEquals(bytes, readNovelImage(Buffer().write(archive.toByteArray())))
        assertArrayEquals(bytes, readNovelImage(Buffer().write(bytes)))
    }

    @Test fun providersKeepTheProxyAndQueryOutsideTheOperationPath() {
        for ((provider, path) in listOf(ImageGenProvider.GPT_RESPONSES to "/responses", ImageGenProvider.OPENAI to "/images/generations")) {
            for (suffix in listOf("", path)) {
                val config = ImageGenConfig(provider, "$root/v1$suffix/$query")
                assertEquals("$root/v1$path$query", config.generationUrl().toString())
                assertEquals("$root/v1$query", config.imageModelListBase())
            }
        }
        for (version in listOf("", "/v1", "/v1beta")) {
            val config = ImageGenConfig(ImageGenProvider.GEMINI, "$root$version/$query", model = "a/b")
            val expected = root + version.ifEmpty { "/v1beta" }
            assertEquals("$expected/models/a%2Fb:generateContent$query", config.generationUrl().toString())
            assertEquals("$expected$query", config.imageModelListBase())
            val preview = checkNotNull(config.geminiRoutePreview())
            assertEquals(version.ifEmpty { "/v1beta" }, preview.version)
            assertEquals("${preview.version}/models/…:generateContent", preview.path)
        }
        for (url in listOf("https://bad:credentials@proxy.invalid/v1", "not a URL")) {
            assertEquals(null, ImageGenConfig(ImageGenProvider.GEMINI, url).geminiRoutePreview())
        }
        val comfy = ImageGenConfig(ImageGenProvider.COMFLY, "$root/$query").imageApiBase()
        for (path in listOf("/prompt", "/history", "/view")) assertEquals("$root$path$query", comfy.imageRoute(path).toString())
    }
}
