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
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
        val audio = "ID3${"0".repeat(16)}"
        withServer({ exchange ->
            requests += exchange.record()
            if (exchange.requestMethod == "GET") {
                exchange.reply(200, """{"items":[{"_id":"fish-id","title":"Demo voice","description":"Sample"}]}""")
            } else exchange.reply(200, audio, "audio/mpeg")
        }) { base ->
            val transport = SpeechTransport()
            val fish = TtsConfig(TtsProvider.FISH_AUDIO, "$base/gateway/fish/", "test-key", "private-model", "fish-id")
            val openAi = TtsConfig(TtsProvider.OPENAI, base, "test-key", "test-model", "test-voice")
            val filters = FishVoiceQuery(" 中文 & title ", FishVoiceType.FEMALE, FishLanguage.JAPANESE, FishSort.SCORE)
            val result = transport.searchFishVoices(fish.baseUrl, filters, fish.apiKey, page = 2)
            assertEquals(listOf(FishVoice("fish-id", "Demo voice", "Sample")), result.voices)
            assertFalse(result.hasMore)
            assertEquals(audio, transport.synthesize(fish, "朗读这一句").decodeToString())
            assertEquals(audio, transport.synthesize(openAi, "Read this").decodeToString())
        }
        val directory = requests.remove()
        assertEquals("/gateway/fish/model", directory.path)
        assertEquals("Bearer test-key", directory.authorization)
        assertEquals("page_size=50&page_number=2&sort_by=score&title=中文 & title&language=ja&tag=female", directory.query)
        val fish = requests.remove()
        assertEquals("/gateway/fish/v1/tts", fish.path)
        assertEquals("Bearer test-key", fish.authorization)
        assertEquals("private-model", fish.model)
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

    @Test fun officialFishDirectoryNeverReceivesTheSynthesisKey() = runBlocking {
        val requests = ConcurrentLinkedQueue<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"items":[{"_id":"fish-id","title":"Demo voice","tags":["clear",null,1]},{"_id":"fish-id"}]}""".toResponseBody()).build()
        }.build()
        val transport = SpeechTransport(client)
        val expected = FishVoicePage(listOf(FishVoice("fish-id", "Demo voice", tags = listOf("clear"))), false)
        assertEquals(expected, transport.searchFishVoices("", FishVoiceQuery()))
        val latest = FishVoiceQuery("Demo", FishVoiceType.MALE, FishLanguage.ANY, FishSort.NEWEST)
        assertEquals(expected, transport.searchFishVoices("https://api.fish.audio./v1/tts", latest, "test-key"))
        assertEquals(2, requests.size)
        val defaults = requests.first().url
        assertEquals("task_count", defaults.queryParameter("sort_by"))
        assertEquals("zh", defaults.queryParameter("language"))
        assertEquals(null, defaults.queryParameter("tag"))
        assertEquals(null, defaults.queryParameter("title"))
        val filtered = requests.last().url
        assertEquals("created_at", filtered.queryParameter("sort_by"))
        assertEquals("male", filtered.queryParameter("tag"))
        assertEquals(null, filtered.queryParameter("language"))
        requests.forEach { request ->
            assertEquals("GET", request.method)
            assertEquals("/model", request.url.encodedPath)
            assertEquals(null, request.header("Authorization"))
        }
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
            val redirect = runCatching { transport.searchFishVoices(fish.baseUrl, FishVoiceQuery()) }.exceptionOrNull() as SpeechException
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

    @Test fun officialFishRejectsUnknownModelsBeforeSynthesis() {
        val fish = TtsConfig(TtsProvider.FISH_AUDIO, apiKey = "test-key", voiceId = "fish-id")
        for (base in listOf("", "https://api.fish.audio./v1/tts")) {
            val result = runCatching { SpeechTransport.ttsEndpoint(fish.copy(baseUrl = base, model = "s3-pro-fere")) }
            assertEquals(SpeechError.NOT_CONFIGURED, (result.exceptionOrNull() as SpeechException).error)
        }
        assertEquals("https://api.fish.audio/v1/tts", SpeechTransport.ttsEndpoint(fish).toString())
        assertEquals("/v1/tts", SpeechTransport.ttsEndpoint(fish.copy(model = "s3-pro-free")).encodedPath)
        assertEquals("/v1/tts", SpeechTransport.ttsEndpoint(fish.copy(model = "drama-3")).encodedPath)
    }

    @Test fun fishAcceptsVersionedBasesAndCompleteSynthesisRoutes() {
        val config = TtsConfig(TtsProvider.FISH_AUDIO, apiKey = "test-key", voiceId = "fish-id")
        for ((input, expected) in listOf(
            "/gateway/v1/" to "/gateway/v1/tts",
            "/gateway/v1/tts/" to "/gateway/v1/tts",
            "/gateway/tts" to "/gateway/tts",
        )) {
            assertEquals(expected, SpeechTransport.ttsEndpoint(config.copy(baseUrl = "https://example.invalid$input")).encodedPath)
        }
    }

    @Test fun rejectsCredentialsOnNonLoopbackCleartext() {
        val settings = AsrConfig(AsrProvider.OPENAI, "http://example.invalid/v1", "test-key")
        val error = runCatching { SpeechTransport.asrEndpoint(settings) }.exceptionOrNull() as SpeechException
        assertEquals(SpeechError.INVALID_ENDPOINT, error.error)
        assertFalse(error.toString().contains("test-key"))
    }

    @Test fun generatesStandaloneVoiceUsingEachProviderFormatAndStyle() = runBlocking {
        val requests = ConcurrentLinkedQueue<Incoming>()
        val wav = "RIFF0000WAVE${"0".repeat(40)}"
        val mp3 = "ID3${"0".repeat(16)}"
        withServer({ exchange ->
            requests += exchange.record()
            if (exchange.requestURI.path == "/v1/tts") exchange.reply(200, mp3, "audio/mpeg")
            else exchange.reply(200, wav, "audio/wav")
        }) { base ->
            val openAi = TtsConfig(TtsProvider.OPENAI, base, "test-key")
            val fish = TtsConfig(TtsProvider.FISH_AUDIO, base, "test-key", voiceId = "configured")
            assertEquals(setOf("mp3", "wav"), openAi.voiceFormats)
            assertEquals(0.25..4.0, openAi.voiceSpeedRange)
            assertEquals(wav, generateVoice(openAi, "Read this", null, 0.75, "Warmly", "wav").decodeToString())
            assertEquals(mp3, generateVoice(fish, "Read this", "requested", 1.25, "Warmly", "mp3").decodeToString())
        }
        val openAi = requests.remove()
        assertEquals("audio/wav", openAi.accept)
        assertEquals(buildJsonObject {
            put("input", "Read this")
            put("model", "gpt-4o-mini-tts")
            put("voice", "alloy")
            put("response_format", "wav")
            put("speed", 0.75)
            put("instructions", "Warmly")
        }, Json.parseToJsonElement(openAi.body))
        val fish = requests.remove()
        assertEquals("audio/mpeg", fish.accept)
        assertEquals(buildJsonObject {
            put("text", "[Warmly] Read this")
            put("reference_id", "requested")
            put("format", "mp3")
            put("prosody", buildJsonObject { put("speed", 1.25) })
        }, Json.parseToJsonElement(fish.body))
    }

    @Test fun invalidOptionsAndUnsupportedModelsDoNotSendSpeechRequests() = runBlocking {
        val calls = AtomicInteger()
        withServer({ exchange ->
            calls.incrementAndGet()
            exchange.reply(500, "Unexpected request")
        }) { base ->
            val unconfigured = TtsConfig(TtsProvider.OPENAI, base)
            val openAi = unconfigured.copy(apiKey = "test-key")
            val fish = openAi.copy(provider = TtsProvider.FISH_AUDIO, voiceId = "configured")
            val unsupported = openAi.copy(model = "tts-1-hd")

            suspend fun reject(config: TtsConfig, error: SpeechError = SpeechError.INVALID_ARGUMENTS,
                text: String = "Hello", voice: String? = null, speed: Double? = null,
                instructions: String? = null, format: String = "mp3",
            ) {
                val failure = runCatching { generateVoice(config, text, voice, speed, instructions, format) }
                assertEquals(error, (failure.exceptionOrNull() as SpeechException).error)
            }

            assertFalse(unconfigured.canChangeVoice)
            assertFalse(unconfigured.canChangeSpeed)
            assertTrue(openAi.canChangeVoice)
            assertTrue(openAi.canChangeSpeed)
            assertFalse(unsupported.canChangeInstructions)
            reject(unconfigured, SpeechError.NOT_CONFIGURED)
            reject(TtsConfig(TtsProvider.SYSTEM), SpeechError.NOT_CONFIGURED)
            reject(openAi, voice = "  ")
            reject(openAi, speed = 0.1)
            reject(openAi, format = "opus")
            reject(fish, instructions = "Quietly] [Whisper")
            reject(unsupported, instructions = "Whisper")
            reject(unsupported, speed = Double.NaN)
            reject(unsupported, text = "X".repeat(MAX_VOICE_TEXT_CHARS + 1))
        }
        assertEquals(0, calls.get())
    }

    @Test fun fishReadingRejectsWrongMimeAndWrongAudioBeforePlayback() = runBlocking {
        val replies = ConcurrentLinkedQueue(listOf(
            "audio/wav" to "ID3${"0".repeat(32)}",
            "application/octet-stream" to "RIFF0000WAVE${"0".repeat(40)}",
        ))
        withServer({ exchange ->
            val (type, bytes) = replies.remove()
            exchange.reply(200, bytes, type)
        }) { base ->
            val transport = SpeechTransport()
            val config = TtsConfig(TtsProvider.FISH_AUDIO, base, "test-key", voiceId = "configured")
            repeat(2) {
                val result = runCatching { transport.synthesize(config, "Hello") }
                assertEquals(SpeechError.INVALID_RESPONSE, (result.exceptionOrNull() as SpeechException).error)
            }
        }
    }

    @Test fun rejectsAudioThatDoesNotMatchTheRequestedFormat() = runBlocking {
        withServer({ exchange -> exchange.reply(200, "ID3${"0".repeat(32)}", "application/octet-stream") }) { base ->
            val config = TtsConfig(TtsProvider.FISH_AUDIO, base, "test-key", voiceId = "configured")
            val result = runCatching { generateVoice(config, "Hello", null, null, null, "wav") }
            assertEquals(SpeechError.INVALID_RESPONSE, (result.exceptionOrNull() as SpeechException).error)
        }
    }

    private data class Incoming(
        val path: String, val query: String?, val authorization: String?, val type: String?,
        val model: String?, val body: String, val accept: String?,
    )

    private fun HttpExchange.record() = Incoming(
        requestURI.path, requestURI.query, requestHeaders.getFirst("Authorization"), requestHeaders.getFirst("Content-Type"),
        requestHeaders.getFirst("model"), requestBody.readBytes().decodeToString(), requestHeaders.getFirst("Accept"),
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
