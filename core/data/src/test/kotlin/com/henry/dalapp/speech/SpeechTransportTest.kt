package com.henry.dalapp.speech

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTransportTest {
    @Test fun transcribesWithTheSelectedProtocol() = runBlocking {
        val requests = ConcurrentLinkedQueue<Incoming>()
        withServer({ exchange ->
            requests += exchange.record()
            exchange.reply(200, """{"text":"  转写好了  "}""")
        }) { base ->
            val transport = SpeechTransport()
            val fakeAudio = "synthetic-audio-file".encodeToByteArray()
            assertEquals("转写好了", transport.transcribe(AsrConfig(AsrProvider.OPENAI, "$base/custom/v1/", "test-key", "whisper-test", "zh"), fakeAudio))
            assertEquals("转写好了", transport.transcribe(AsrConfig(AsrProvider.DEEPSEEK, base, "test-key", "ignored-model", "en"), fakeAudio))
        }
        val openAi = requests.remove()
        assertEquals("/custom/v1/audio/transcriptions", openAi.path)
        assertEquals("Bearer test-key", openAi.authorization)
        assertTrue(openAi.type.orEmpty().startsWith("multipart/form-data;"))
        assertTrue(openAi.body.contains("name=\"file\"; filename=\"speech.wav\""))
        assertTrue(openAi.body.contains("synthetic-audio-file"))
        assertTrue(openAi.body.contains("name=\"model\""))
        assertTrue(openAi.body.contains("whisper-test"))
        assertTrue(openAi.body.contains("name=\"language\""))
        assertTrue(openAi.body.contains("name=\"response_format\""))
        val deepSeek = requests.remove()
        assertEquals("/v1/tools/asr", deepSeek.path)
        assertTrue(deepSeek.body.contains("name=\"file\"; filename=\"speech.wav\""))
        assertFalse(deepSeek.body.contains("name=\"model\""))
        assertFalse(deepSeek.body.contains("name=\"language\""))
        assertFalse(deepSeek.body.contains("name=\"response_format\""))
    }

    @Test fun fishSearchAndSynthesisUseDifferentEndpoints() = runBlocking {
        val requests = ConcurrentLinkedQueue<Incoming>()
        withServer({ exchange ->
            requests += exchange.record()
            if (exchange.requestMethod == "GET") {
                exchange.reply(200, """{"items":[{"_id":"fish-id","title":"Demo voice","description":"Sample"}]}""")
            } else exchange.reply(200, "audio fixture", "audio/mpeg")
        }) { base ->
            val transport = SpeechTransport()
            val fish = TtsConfig(TtsProvider.FISH_AUDIO, "$base/v1", "test-key", voiceId = "fish-id")
            val openAi = TtsConfig(TtsProvider.OPENAI, base, "test-key", "test-model", "test-voice")
            assertEquals(listOf(FishVoice("fish-id", "Demo voice", "Sample")), transport.searchFishVoices(fish, "中文 & title"))
            assertEquals("audio fixture", transport.synthesize(fish, "朗读这一句").decodeToString())
            assertEquals("audio fixture", transport.synthesize(openAi, "Read this").decodeToString())
        }
        val directory = requests.remove()
        assertEquals("/model", directory.path)
        assertEquals("page_size=24&page_number=1&title=中文 & title", directory.query)
        val fish = requests.remove()
        assertEquals("/v1/tts", fish.path)
        assertEquals("s3-pro", fish.model)
        assertEquals(buildJsonObject {
            put("text", "朗读这一句")
            put("reference_id", "fish-id")
            put("format", "mp3")
        }, Json.parseToJsonElement(fish.body))
        val openAi = requests.remove()
        assertEquals("/v1/audio/speech", openAi.path)
        assertEquals(buildJsonObject {
            put("input", "Read this")
            put("model", "test-model")
            put("voice", "test-voice")
            put("response_format", "mp3")
        }, Json.parseToJsonElement(openAi.body))
    }

    @Test fun throttlingAndRedirectNeverSendASecondRequest() = runBlocking {
        val count = AtomicInteger()
        withServer({ exchange ->
            count.incrementAndGet()
            if (exchange.requestURI.path == "/v1/tts") {
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.reply(503, "private provider text")
            } else {
                exchange.responseHeaders.add("Location", "/unexpected")
                exchange.reply(307, "private provider text")
            }
        }) { base ->
            val transport = SpeechTransport()
            val fish = TtsConfig(TtsProvider.FISH_AUDIO, base, "test-key", voiceId = "fish-id")
            val rejected = runCatching { transport.synthesize(fish, "private input") }.exceptionOrNull() as SpeechException
            assertEquals(SpeechError.HTTP, rejected.error)
            assertEquals(503, rejected.httpStatus)
            assertFalse(rejected.toString().contains("private"))
            val redirect = runCatching { transport.searchFishVoices(fish, "") }.exceptionOrNull() as SpeechException
            assertEquals(307, redirect.httpStatus)
            assertEquals(2, count.get())
        }
    }

    @Test fun cancellationClosesAnInFlightSynthesisConnection() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val transport = SpeechTransport()
            val settings = TtsConfig(TtsProvider.FISH_AUDIO, "http://127.0.0.1:${server.localPort}", "test-key", voiceId = "fish-id")
            val request = launch(Dispatchers.IO) { transport.synthesize(settings, "fixture") }
            server.accept().use { socket ->
                socket.soTimeout = 5000
                val input = socket.getInputStream().bufferedReader()
                assertTrue(input.readLine().startsWith("POST /v1/tts "))
                var bodySize = 0
                while (true) {
                    val line = input.readLine() ?: error("Truncated headers")
                    if (line.isEmpty()) break
                    if (line.substringBefore(':').equals("Content-Length", ignoreCase = true)) {
                        bodySize = line.substringAfter(':').trim().toInt()
                    }
                }
                assertTrue(bodySize > 0)
                repeat(bodySize) { assertTrue(input.read() >= 0) }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nContent-Length: 500\r\n\r\npartial".encodeToByteArray())
                    flush()
                }
                withTimeout(5000) { request.cancelAndJoin() }
                val afterCancel = try { input.read() } catch (_: SocketException) { -1 }
                assertEquals(-1, afterCancel)
            }
        }
    }

    @Test fun rejectsCredentialsOnNonLoopbackCleartext() {
        val settings = AsrConfig(AsrProvider.OPENAI, "http://example.invalid/v1", "test-key")
        val error = runCatching { SpeechTransport.asrEndpoint(settings) }.exceptionOrNull() as SpeechException
        assertEquals(SpeechError.INVALID_ENDPOINT, error.error)
        assertFalse(error.toString().contains("test-key"))
    }

    private data class Incoming(
        val path: String, val query: String?, val authorization: String?, val type: String?,
        val model: String?, val body: String,
    )

    private fun HttpExchange.record() = Incoming(
        requestURI.path, requestURI.query, requestHeaders.getFirst("Authorization"), requestHeaders.getFirst("Content-Type"),
        requestHeaders.getFirst("model"), requestBody.readBytes().decodeToString(),
    )

    private fun HttpExchange.reply(code: Int, text: String, type: String = "application/json") {
        val body = text.encodeToByteArray()
        responseHeaders.add("Content-Type", type)
        sendResponseHeaders(code, body.size.toLong())
        responseBody.write(body)
    }

    private suspend fun withServer(handle: (HttpExchange) -> Unit, block: suspend (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> exchange.use(handle) }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }
}
