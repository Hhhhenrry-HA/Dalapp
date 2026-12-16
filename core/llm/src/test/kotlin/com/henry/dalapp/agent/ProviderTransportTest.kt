package com.henry.dalapp.agent

import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderTransportTest {
    @Test fun explicitRetryAfterZeroCannotReplayChatPost() = runBlocking {
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                attempts.incrementAndGet()
                it.responseHeaders.add("Retry-After", "0")
                it.sendResponseHeaders(503, -1)
            }
        }
        server.start()
        try {
            val request = Request.Builder().url("http://127.0.0.1:${server.address.port}/").post("".toRequestBody()).build()
            val chat = LlmChatRequest(preset = ModelPreset(name = "local", provider = ProviderType.OPENAI_COMPATIBLE,
                model = "test"), systemPrompt = "", messages = emptyList())
            val failure = runCatching {
                ProviderTransport(OkHttpClient()).stream(chat, request, "", OpenAiChatAdapter.Accumulator()) {}
            }.exceptionOrNull()
            assertEquals(503, (failure as ProviderRequestException).requestLog.statusCode)
            assertEquals(1, attempts.get())
        } finally {
            server.stop(0)
        }
    }

    @Test fun stopClosesConnectionDuringUnterminatedSseLine() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/").post("".toRequestBody()).build()
            val chat = LlmChatRequest(preset = ModelPreset(name = "local", provider = ProviderType.OPENAI_COMPATIBLE,
                model = "test"), systemPrompt = "", messages = emptyList())
            val first = CompletableDeferred<String>()
            val reading = launch(Dispatchers.IO) {
                ProviderTransport(OkHttpClient()).stream(chat, request, "", OpenAiChatAdapter.Accumulator()) {
                    first.complete(it.text)
                }
            }
            server.accept().use { socket ->
                socket.soTimeout = 5000
                val input = socket.getInputStream().bufferedReader()
                while (!input.readLine().isNullOrEmpty()) { /* Headers of the empty POST. */ }
                val output = socket.getOutputStream().bufferedWriter()
                output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
                output.write("data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\ndata: {")
                output.flush()
                withTimeout(5000) {
                    assertEquals("first", first.await())
                    reading.cancelAndJoin()
                }
                assertEquals(-1, input.read())
            }
        }
    }
}
