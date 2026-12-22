package com.henry.dalapp.agent

import java.io.File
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
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageGenPreviewTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun cancelledSecondDownloadCleansTheFirstImageBeforeAnyResultIsPublished() = runBlocking {
        val cache = tmp.newFolder()
        val fixture = PreviewFixture(tmp.newFolder(), stallSecond = true)
        val work = launch {
            fixture.client.withPreview(fixture.config, ImageGenRequest("test"), cache) {
                error("An incomplete preview must not be published")
            }
        }
        withTimeout(5_000) { fixture.secondStarted.await() }
        assertEquals(1, cache.walkTopDown().count(File::isFile))
        withTimeout(5_000) { work.cancelAndJoin() }
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun failedAndFinishedPreviewsRemoveOnlyTheirOwnFiles() = runBlocking {
        val cache = tmp.newFolder()
        val unrelated = File(cache, "keep").apply { writeText("fixture") }
        for (failSecond in listOf(true, false)) {
            val fixture = PreviewFixture(tmp.newFolder(), failSecond = failSecond)
            val result = runCatching {
                fixture.client.withPreview(fixture.config, ImageGenRequest("test"), cache) { preview ->
                    assertFalse(failSecond)
                    assertEquals(2, preview.attachments.count { File(it.localPath).isFile })
                }
            }
            assertEquals(failSecond, result.isFailure)
            if (failSecond) assertTrue(result.exceptionOrNull() is ImageServiceFailure)
            assertEquals(listOf(unrelated), cache.listFiles()!!.toList())
        }
    }

    private class PreviewFixture(output: File, stallSecond: Boolean = false, failSecond: Boolean = false) {
        val secondStarted = CompletableDeferred<Unit>()
        private val cancellation = CountDownLatch(1)
        private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4)
        val config = ImageGenConfig(provider = ImageGenProvider.COMFLY, baseUrl = "https://preview-fixture.invalid",
            comflyWorkflowJson = """{"1":{"inputs":{"text":""}},"3":{"inputs":{"seed":1}},
                "2":{"inputs":{"text":""}},"4":{"inputs":{"width":512,"height":512}},"5":{"inputs":{"images":["3",0]}}}""")
        val client = ImageGenClient(output, OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) { cancellation.countDown() }
            })
            .addInterceptor { chain ->
                val request = chain.request()
                val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                val body = when (request.url.encodedPath) {
                    "/prompt" -> """{"prompt_id":"fixture"}""".toResponseBody()
                    "/history" -> """{"fixture":{"outputs":{"5":{"images":[{"filename":"first.png"},{"filename":"second.png"}]}}}}""".toResponseBody()
                    "/view" -> {
                        if (request.url.queryParameter("filename") == "second.png") {
                            if (stallSecond) {
                                secondStarted.complete(Unit)
                                check(cancellation.await(10, TimeUnit.SECONDS)) { "Preview download was not cancelled" }
                                throw IOException("cancelled fixture")
                            }
                            if (failSecond) response.code(500)
                        }
                        png.toResponseBody()
                    }
                    else -> error("Unexpected request: ${request.url}")
                }
                response.body(body).build()
            }.build())
    }
}
