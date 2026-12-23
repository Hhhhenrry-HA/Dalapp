package com.henry.dalapp.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class McpIsolationTest {
    @Test fun endpointAndHeadersCannotChangeRoutingOrSupplySessionIdentity() {
        for (url in listOf("https://github.com/example/project", "https://example.test/repo.git", "https://user@example.test/",
            "https://example.test#other", "file:///tmp/thing", "https://example.test\\@x")) assertNull(McpEndpoint.host(url))
        for (key in listOf("hoST", "Proxy-Authorization", "mcp-session-id", "Content-length", "Transfer-Encoding", "mcp-protocol-version")) {
            assertFalse(McpEndpoint.header(key, "test"))
        }
        assertFalse(McpEndpoint.header("X-Auth", "abc\nX: test"))
        assertTrue(McpEndpoint.header("Authorization", "Bearer value"))
    }

    @Test fun sameDisplaySlugCannotRerouteCallsAndRevocationWhileWaitingPreventsDispatch() = runBlocking {
        val list = kotlinx.serialization.json.Json.parseToJsonElement("""[{"name":"find.file"},{"name":"find_file"}]""") as kotlinx.serialization.json.JsonArray
        val config = McpServerConfig(name = "搜索甲", url = "https://files.example.test/mcp?key=private",
            headers = mapOf("Authorization" to "secret"))
        val first = mcpDescriptors(config.id, config.name, list)
        val second = mcpDescriptors("different", "搜索乙", list)
        val names = (first + second).map { it.qualifiedName }
        assertEquals(4, names.toSet().size)
        assertTrue(names.all { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) })
        val reordered = mcpDescriptors(config.id, config.name, kotlinx.serialization.json.JsonArray(list.reversed()))
        assertEquals(first.first(), reordered.last())
        var enabled = true
        val tool = McpHttpClient().toAgentTool(config, first.first()) { enabled }
        val prepared = tool.prepare(buildJsonObject {})
        assertEquals(buildJsonObject {
            put("server", kotlinx.serialization.json.JsonPrimitive(config.name))
            put("host", kotlinx.serialization.json.JsonPrimitive("files.example.test"))
            put("tool", kotlinx.serialization.json.JsonPrimitive("find.file"))
        }, prepared.preview)
        enabled = false
        assertEquals(ToolOutcomeStatus.FAILED, prepared().status)
    }

    @Test fun eventStreamOnlyAcceptsTheReplyToThisRequest() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            web.enqueue(MockResponse.Builder().body("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26"}}""").build())
            web.enqueue(MockResponse.Builder().code(202).build())
            val data = listOf(
                """data: {"jsonrpc":"2.0","method":"notifications/progress"}""",
                """data: {"jsonrpc":"2.0","id":777,"result":{"tools":[]}}""",
                """data: {"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"wanted"}]}}""",
                """data: {"jsonrpc":"2.0","id":3,"result":{"tools":[{"name":"other"}]}}""",
            ).joinToString("\r\n\r\n", postfix = "\r\n\r\n")
            web.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(data).build())
            val config = McpServerConfig(name = "Test", url = web.url("/events").toString())
            assertEquals("wanted", McpHttpClient().discoverTools(config).single().remoteName)
        }
    }

    @Test fun draftOfTheSameIdCannotReceiveOrReplaceTheLiveSession() = runBlocking {
        MockWebServer().use { web ->
            web.start()
            fun rpc(id: Int, result: String, sid: String? = null) {
                val builder = MockResponse.Builder().body("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
                sid?.let { builder.addHeader("Mcp-Session-Id", it) }
                web.enqueue(builder.build())
            }
            for ((id, token) in listOf(1 to "live", 3 to "draft")) {
                rpc(id, """{"protocolVersion":"2025-03-26"}""", token)
                web.enqueue(MockResponse.Builder().code(202).build())
                rpc(id + 1, """{"tools":[{"name":"search"}]}""")
            }
            rpc(5, """{"content":[]}""")
            val client = McpHttpClient()
            val actual = McpServerConfig(name = "Test", url = web.url("/live").toString(), headers = mapOf("Authorization" to "live-key"))
            client.discoverTools(actual)
            client.discoverTools(actual.copy(url = web.url("/draft").toString(), headers = emptyMap()), retain = false)
            client.callTool(actual, "search", buildJsonObject {})
            val sent = List(7) { web.takeRequest().headers }
            assertEquals(listOf(null, "live", "live", null, "draft", "draft", "live"), sent.map { it["Mcp-Session-Id"] })
            assertTrue(sent.subList(3, 6).all { it["Authorization"] == null })
            assertEquals("live-key", sent.last()["Authorization"])
        }
    }
}
