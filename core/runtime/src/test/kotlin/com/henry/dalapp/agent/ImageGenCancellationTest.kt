package com.henry.dalapp.agent

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageGenCancellationTest {
    private val base = "https://image-fixture.invalid"

    @Test fun eachBackendCancelsWhileWaitingForTheResponse() = runBlocking {
        for ((provider, path) in listOf(
            ImageGenProvider.OPENAI to "/images/generations",
            ImageGenProvider.GPT_RESPONSES to "/responses",
            ImageGenProvider.GEMINI to "/v1beta/models/fixture:generateContent",
            ImageGenProvider.NOVELAI to "/ai/generate-image-stream",
            ImageGenProvider.COMFLY to "/prompt",
        )) assertCancelled(provider, path, stallBody = false)
    }

    @Test fun cancellationReachesStreamingBodiesPollsAndImageDownloads() = runBlocking {
        assertCancelled(ImageGenProvider.NOVELAI, "/ai/generate-image-stream", stallBody = true)
        assertCancelled(ImageGenProvider.COMFLY, "/history", stallBody = true)
        assertCancelled(ImageGenProvider.COMFLY, "/view", stallBody = true)
        assertCancelled(ImageGenProvider.OPENAI, "/generated-image", stallBody = true)
    }

    private suspend fun assertCancelled(provider: ImageGenProvider, path: String, stallBody: Boolean) =
        kotlinx.coroutines.coroutineScope {
            val waiting = CompletableDeferred<Call>()
            val cancelled = CountDownLatch(1)
            val cancelledCall = CompletableDeferred<Call>()
            val requests = mutableListOf<String>()
            fun stall(call: Call): Nothing {
                waiting.complete(call)
                check(cancelled.await(10, TimeUnit.SECONDS)) { "Call never cancelled: $provider $path" }
                throw IOException("cancelled fixture")
            }
            val client = OkHttpClient.Builder()
                .eventListener(object : EventListener() {
                    override fun canceled(call: Call) {
                        cancelledCall.complete(call)
                        cancelled.countDown()
                    }
                })
                .addInterceptor { chain ->
                    val req = chain.request()
                    val current = req.url.encodedPath
                    synchronized(requests) { requests += current }
                    val body = when (current) {
                        path -> {
                            if (!stallBody) stall(chain.call())
                            object : ResponseBody() {
                                private val data = object : Source {
                                    override fun read(sink: Buffer, byteCount: Long): Long = stall(chain.call())
                                    override fun timeout() = Timeout.NONE
                                    override fun close() = Unit
                                }.buffer()
                                override fun source() = data
                                override fun contentType() = null
                                override fun contentLength() = -1L
                            }
                        }
                        "/prompt" -> """{"prompt_id":"fixture"}""".toResponseBody()
                        "/history" -> """{"fixture":{"outputs":{"5":{"images":[{"filename":"test.png"}]}}}}""".toResponseBody()
                        "/images/generations" -> """{"data":[{"url":"$base/generated-image"}]}""".toResponseBody()
                        else -> error("Unexpected request to $current")
                    }
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
                }.build()
            val generator = ImageGenClient(httpClient = client, downloadClient = client, saveImage = { _, _, _ ->
                error("A cancelled request must not save a file")
            })
            val config = ImageGenConfig(provider = provider, baseUrl = base,
                apiKey = if (provider == ImageGenProvider.COMFLY) "fixture:password" else "fixture", model = if (provider == ImageGenProvider.NOVELAI) provider.defaultModel else "fixture",
                comflyWorkflowJson = """{"1":{"inputs":{"text":""}},"3":{"inputs":{"seed":1}},
                    "2":{"inputs":{"text":""}},"4":{"inputs":{"width":512,"height":512}},"5":{"inputs":{"images":["3",0]}}}""")
            val generation = launch { generator.generate(config, "fixture prompt") }
            val call = withTimeout(5_000) { waiting.await() }
            withTimeout(5_000) { generation.cancelAndJoin() }
            assertTrue(generation.isCancelled)
            assertTrue(call.isCanceled())
            assertEquals(call, withTimeout(5_000) { cancelledCall.await() })
            assertEquals(1, synchronized(requests) { requests.count { it == path } })
        }
}
