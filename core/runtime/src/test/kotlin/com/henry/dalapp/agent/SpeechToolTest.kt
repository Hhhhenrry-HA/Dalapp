package com.henry.dalapp.agent

import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.speech.TtsProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SpeechToolTest {
    @Test fun configuredVoiceCreatesOneReplayableReceiptAndRechecksSettings() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val data = "ID3" + "0".repeat(32)
            server.enqueue(MockResponse.Builder().addHeader("Content-Type", "audio/mpeg").body(data).build())
            val initial = TtsConfig(TtsProvider.OPENAI, server.url("/v1").toString(), "fixture-only", voiceId = "alloy")
            var current = initial
            val tool = SpeechTool(initial, { current }) { name, mime, bytes, transcript ->
                assertEquals(data, bytes.decodeToString())
                MessageAttachment(name = name, mimeType = mime, localPath = "private-audio-path",
                    sizeBytes = bytes.size.toLong(), transcript = transcript)
            }
            val args = buildJsonObject { put("text", "晚安") }
            val result = tool.execute(args)
            assertEquals(ToolOutcomeStatus.SUCCEEDED, result.status)
            val file = result.attachments.single()
            assertEquals("晚安", file.transcript)
            assertEquals("audio/mpeg", file.mimeType)
            assertEquals(file.name, Json.parseToJsonElement(result.contentJson).jsonObject["fileName"]?.jsonPrimitive?.content)
            assertFalse(result.contentJson.contains(file.localPath))
            assertFalse(result.contentJson.contains(initial.apiKey))
            val body = Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
            assertEquals(JsonPrimitive(initial.voiceId), body["voice"])
            assertEquals(JsonPrimitive(file.transcript), body["input"])
            assertEquals(ToolOutcomeStatus.FAILED, tool.execute(JsonObject(args + ("speed" to JsonPrimitive("fast")))).status)
            current = TtsConfig()
            assertEquals(ToolOutcomeStatus.FAILED, tool.execute(args).status)
            assertEquals(1, server.requestCount)
        }
    }
}
