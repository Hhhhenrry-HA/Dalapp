package com.henry.dalapp.mobile

import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class McpJourneyTest : OriginalScreenJourney() {
    // Refreshing a catalogue must not invoke a side effect. A confirmed call must reach
    // the original service exactly once, without sending the service secret to the model.
    @Test fun refreshAndRestartNeverReplayTheApprovedMcpCall() {
        val name = "校对"
        val label = "稿件"
        val endpoint = "https://tools.invalid/mcp"
        val key = "private-sample-token"
        val answer = "修改已登记"
        var invoked = 0
        respond = { upload ->
            val body = Json.parseToJsonElement(upload.body).jsonObject
            responseCode = 200
            when {
                upload.url == endpoint -> {
                    check(upload.headers.contains(key))
                    val reply = when (body.string("method")) {
                        "initialize" -> """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"proof","version":"1"}}"""
                        "notifications/initialized" -> { responseCode = 202; "" }
                        "tools/list" -> """{"tools":[{"name":"mark","description":"登记","inputSchema":{"type":"object","properties":{}}}]}"""
                        "tools/call" -> {
                            check(body.getValue("params").jsonObject.string("name") == "mark")
                            invoked++
                            """{"content":[{"type":"text","text":"receipt-918"}]}"""
                        }
                        else -> error("unexpected MCP request")
                    }
                    if (reply.isEmpty()) "" else """{"jsonrpc":"2.0","id":${body["id"]},"result":$reply}"""
                }
                body.getValue("messages").jsonArray.last().jsonObject.string("role") == "tool" -> {
                    check(upload.body.contains("receipt-918"))
                    frame(buildJsonObject { put("content", answer) }, "stop")
                }
                else -> {
                    val tools = body.getValue("tools").jsonArray.map { it.jsonObject.getValue("function").jsonObject.string("name") }
                    tool(tools.single { it.startsWith("mcp_") }, buildJsonObject {})
                }
            }
        }
        home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            runBlocking {
                val id = models.create(name)
                models.saveProfile(ProviderProfile(name = "服务", baseUrl = "https://model.invalid",
                    apiKey = "sample", models = listOf(ProviderModel(modelId = "main", supportsReasoning = false))))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
            }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                button(getString(R.string.settings_mcp))
                button(getString(R.string.ext_mcp))
                for ((i, value) in listOf(label, endpoint, key).withIndex()) await {
                    nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                        .elementAtOrNull(i)?.invoke(AnnotatedString(value)) == true
                }
                button(getString(R.string.ext_refresh))
                await { has("mark") }
                button(name)
                button(getString(R.string.ext_save))
                await { has(getString(R.string.ext_paused)) }
                icon(label)
                await { has(getString(R.string.ext_authorized, 1)) }
            }
        }
        home(false).use { h ->
            screen(AndroidResident { h }) {
                button(name)
                type("把修改登记一下")
                icon(getString(R.string.composer_send))
                button(getString(R.string.resident_review))
                await { has(label) }
                assertEquals(0, invoked)
                button(getString(R.string.resident_allow))
                await { has(answer) }
            }
        }
        home(false).use { h ->
            screen(AndroidResident { h }) {
                button(name)
                await { has(answer) }
            }
            // A removed grant must stay removed. A stale switch must not start
            // a replacement service or carry the old secret to its new address.
            val previous = h.tools("list").jsonArray.single().jsonObject
            screen(AndroidResident { h }) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                button(getString(R.string.settings_mcp))
                button(getString(R.string.ext_draft))
                button(name)
                button(getString(R.string.ext_save))
                await { has(getString(R.string.ext_none)) }
            }
            val revoked = h.tools("list").jsonArray.single().jsonObject
            assertTrue(revoked.getValue("grant").jsonArray.isEmpty())
            assertTrue(revoked.flag("enabled"))
            assertTrue(revoked.flag("has_key"))
            fun staleSwitch(on: Boolean) = h.tools("toggle_mcp") {
                val item = previous.getValue("item").jsonObject
                put("id", item.getValue("id"))
                put("revision", item.getValue("revision"))
                put("seen", previous.getValue("grant"))
                put("enabled", on)
            }
            assertThrows(NativeBinding.Failure::class.java) { staleSwitch(false) }
            fun replace(keepKey: Boolean) = h.tools("save") {
                val item = revoked.getValue("item").jsonObject
                put("id", item.getValue("id"))
                put("revision", item.getValue("revision"))
                put("seen", revoked.getValue("grant"))
                put("kind", "mcp")
                put("name", label)
                put("endpoint", "https://replacement.invalid/mcp")
                put("token", "")
                put("keep_key", keepKey)
                putJsonArray("header_rows") {}
                putJsonArray("grant") {}
            }
            assertThrows(NativeBinding.Failure::class.java) { replace(true) }
            replace(false)
            assertThrows(NativeBinding.Failure::class.java) { staleSwitch(true) }
        }
        home(false).use { h ->
            val row = h.tools("list").jsonArray.single().jsonObject
            assertFalse(row.flag("enabled"))
            assertFalse(row.flag("has_key"))
            assertTrue(row.getValue("grant").jsonArray.isEmpty())
            assertEquals("https://replacement.invalid/mcp", row.getValue("config").jsonObject.string("endpoint"))
        }
        assertEquals(1, invoked)
        assertTrue(calls.none { it.body.contains(key) || (it.url != endpoint && it.headers.contains(key)) })
    }

}

internal class SearchServiceJourneyTest : OriginalScreenJourney() {
    // A removed grant or a stale settings page must never send another private query or API key.
    @Test fun searchUsesTheSelectedFriendsGrantAndKeepsRevocationAfterRestart() {
        val name = "编辑"
        val label = "资料检索"
        val key = "offline-secret"
        val query = "检索原文"
        val done = "找到了原文"
        val selection = ProviderModel(modelId = "main", supportsReasoning = false)
        home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            runBlocking {
                val id = models.create(name)
                models.saveProfile(ProviderProfile(name = "服务", baseUrl = "https://model.invalid",
                    apiKey = "sample", models = listOf(selection)))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                button(getString(R.string.settings_search))
                button(getString(R.string.ext_exa))
                type(label)
                await {
                    nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                        .elementAtOrNull(2)?.invoke(AnnotatedString(key)) == true
                }
                button(name)
                button(getString(R.string.ext_save))
                await { has(getString(R.string.ext_authorized, 1)) }
            }
            val row = h.tools("list").jsonArray.single().jsonObject
            assertFalse(row.toString().contains(key))
            val item = row.getValue("item").jsonObject
            respond = { upload ->
                val body = Json.parseToJsonElement(upload.body).jsonObject
                when {
                    upload.url == "https://api.exa.ai/search" ->
                        """{"results":[{"title":"原件","url":"https://source.invalid/page","highlights":["关键原文"]}]}"""
                    body.getValue("messages").jsonArray.last().jsonObject.string("role") == "tool" ->
                        frame(buildJsonObject { put("content", done) }, "stop")
                    else -> tool("web_search", buildJsonObject {
                        put("service", item.string("id"))
                        put("query", query)
                    })
                }
            }
            screen(resident) {
                button(name)
                type(query)
                icon(getString(R.string.composer_send))
                button(getString(R.string.resident_review))
                await { has(label) }
                button(getString(R.string.resident_allow))
                await { has(done) }
            }
            assertTrue(calls.single { it.url == "https://api.exa.ai/search" }.headers.contains(key))
            assertTrue(calls.last().body.contains("关键原文"))
            assertTrue(calls.none { it.body.contains(key) })
            // Changing providers must not move an authorization or secret. Restoring
            // the original channel must leave the previous revision unusable.
            fun channels() = h.tools("channels") { put("kind", "web") }.jsonObject
            fun select(state: JsonObject, next: String, revoke: Boolean = false) = h.tools("select_channel") {
                put("kind", "web")
                put("stamp", state.getValue("stamp"))
                put("selected", state.getValue("selected"))
                put("next", next)
                put("label", "Tavily")
                if (revoke) putJsonObject("edit") {
                    put("name", label)
                    put("endpoint", "https://api.exa.ai/search")
                    put("token", "")
                    put("max_results", row.getValue("config").jsonObject.getValue("max_results"))
                    putJsonArray("grant") {}
                }
            }
            val original = channels()
            select(original, "tavily")
            val other = channels()
            assertFalse(other.toString().contains(key))
            assertFalse(other.getValue("current").jsonObject.flag("has_key"))
            assertTrue(other.getValue("current").jsonObject.getValue("grant").jsonArray.isEmpty())
            assertFalse(other.flag("available"))
            select(other, "")
            assertEquals("", channels().string("selected"))
            select(channels(), "exa")
            val restored = channels()
            assertTrue(restored.getValue("current").jsonObject.flag("has_key"))
            assertEquals(row.getValue("grant"), restored.getValue("current").jsonObject.getValue("grant"))
            assertThrows(NativeBinding.Failure::class.java) { select(original, "", true) }
            fun revoke() = select(restored, "exa", true)
            revoke()
            assertThrows(NativeBinding.Failure::class.java) { revoke() }
            assertTrue(channels().getValue("current").jsonObject.getValue("grant").jsonArray.isEmpty())
        }
        home(false).use { h ->
            val row = h.tools("channels") { put("kind", "web") }.jsonObject.getValue("current").jsonObject
            assertTrue(row.getValue("grant").jsonArray.isEmpty())
            assertTrue(row.flag("has_key"))
        }
    }
}
