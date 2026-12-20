package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.LlmAdapter
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.LlmChatResult
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.StreamDraft
import com.henry.dalapp.env.DalappHostBlocker.JAVA_17_REQUIRED
import com.henry.dalapp.env.DalappHostBlocker.LINGER_REQUIRED
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeploymentPreparationTest {
    @Test fun plannerCannotAddActionsOrCommandText() {
        val allowed = setOf(JAVA_17_REQUIRED)
        assertEquals(allowed, parseHostPreparation("""{"actions":["JAVA_17_REQUIRED"],"advice":"安装运行环境。"}""", allowed).actions)
        assertTrue(parseHostPreparation("""{"actions":[],"advice":"请联系管理员。"}""", allowed).actions.isEmpty())
        assertEquals(allowed, parseHostPreparation("```json\n{\"actions\":[\"JAVA_17_REQUIRED\"],\"advice\":\"安装运行环境。\"}\n```", allowed).actions)
        for (invalid in listOf(
            """{"actions":["LINGER_REQUIRED"],"advice":"unoffered"}""",
            """{"actions":["JAVA_17_REQUIRED","JAVA_17_REQUIRED"],"advice":"repeat"}""",
            """{"actions":["JAVA_17_REQUIRED"],"advice":"extra","command":"reboot"}""",
            """{"actions":[{"name":"JAVA_17_REQUIRED","command":"reboot"}],"advice":"injected"}""",
            "Sure:\n```json\n{\"actions\":[],\"advice\":\"prose around the fence\"}\n```",
        )) {
            assertTrue(runCatching { parseHostPreparation(invalid, allowed) }.isFailure)
        }
    }

    @Test fun selectedModelReceivesOnlyAnIsolatedInspectionAndNoTools() = runBlocking {
        val preset = ModelPreset(name = "assistant service", model = "assistant model")
        val adapter = object : LlmAdapter {
            override suspend fun fetchModels(preset: ModelPreset) = error("No discovery in preparation")
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                assertEquals(preset, request.preset)
                assertEquals(null, request.conversationId)
                assertTrue(request.tools.isEmpty())
                val data = Json.parseToJsonElement(request.messages.single().content).jsonObject
                assertEquals(setOf("assistantName", "blockers", "offered", "inspection"), data.keys)
                assertEquals("测试助手", data.getValue("assistantName").jsonPrimitive.content)
                assertEquals("debian", data.getValue("inspection").jsonObject.getValue("distro").jsonPrimitive.content)
                val log = RequestLogEntry(provider = preset.provider, model = preset.model, url = "mock", statusCode = 200)
                return LlmChatResult("""{"actions":["JAVA_17_REQUIRED"],"advice":"先准备运行环境。"}""", requestLog = log)
            }
        }
        assertEquals(setOf(JAVA_17_REQUIRED), suggestHostPreparation(adapter, preset, "测试助手",
            setOf(JAVA_17_REQUIRED, LINGER_REQUIRED), setOf(JAVA_17_REQUIRED), mapOf("distro" to "debian")).actions)
    }
}
