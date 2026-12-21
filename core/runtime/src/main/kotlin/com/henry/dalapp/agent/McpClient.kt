package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private class McpFailure(message: String) : IOException(message)

private val MCP_JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

@Serializable
data class McpServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    override fun toString() = "McpServerConfig(id=$id, enabled=$enabled)"
}

@Serializable
data class McpToolDescriptor(
    val serverId: String,
    val serverName: String,
    val remoteName: String,
    val qualifiedName: String,
    val description: String,
    val inputSchema: JsonObject,
)

/**
 * 100% 自主干净的标准 MCP 客户端（JSON-RPC 2.0 over Streamable HTTP + SSE 响应解析）。
 * 零第三方 fork 依赖：复用 OkHttp 完成 initialize -> notifications/initialized -> tools/list -> tools/call。
 */
class McpHttpClient(
    httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build(),
) {
    private val httpClient = httpClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val idCounter = AtomicInteger(1)
    private val sessionIds = LinkedHashMap<String, String>()

    suspend fun discoverTools(server: McpServerConfig): List<McpToolDescriptor> = mcpOperation {
        initializeSession(server)
        val result = rpcCall(
            server = server,
            method = "tools/list",
            params = buildJsonObject {},
        )
        val toolsArr = result["tools"]?.jsonArray ?: JsonArray(emptyList())
        val slug = slugify(server.name)
        toolsArr.mapNotNull { elem ->
            val obj = elem.jsonObject
            val remoteName = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val desc = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val schema = obj["inputSchema"]?.jsonObject ?: buildJsonObject { put("type", JsonPrimitive("object")) }
            McpToolDescriptor(
                serverId = server.id,
                serverName = server.name,
                remoteName = remoteName,
                qualifiedName = "mcp__${slug}__${remoteName}",
                description = "[MCP:${server.name}] $desc".trim(),
                inputSchema = schema,
            )
        }
    }

    suspend fun callTool(
        server: McpServerConfig,
        remoteName: String,
        arguments: JsonObject,
    ): ToolExecutionResult = mcpOperation {
        if (!sessionIds.containsKey(server.id)) {
            try {
                initializeSession(server)
            } catch (e: CancellationException) {
                throw e
            } catch (_: McpFailure) {
                // Some legacy servers accept tool calls without a session.
            }
        }
        val result = rpcCall(
            server = server,
            method = "tools/call",
            params = buildJsonObject {
                put("name", JsonPrimitive(remoteName))
                put("arguments", arguments)
            },
        )
        val isError = result["isError"]?.jsonPrimitive?.booleanOrNull == true
        val contentBlocks = result["content"]?.jsonArray
        val textSummary = contentBlocks?.mapNotNull { block ->
            val obj = block.jsonObject
            obj["text"]?.jsonPrimitive?.contentOrNull
                ?: obj["data"]?.jsonPrimitive?.contentOrNull
        }?.joinToString("\n").orEmpty()

        ToolExecutionResult(
            status = if (isError) ToolOutcomeStatus.FAILED else ToolOutcomeStatus.SUCCEEDED,
            contentJson = buildJsonObject {
                put("ok", JsonPrimitive(!isError))
                put("server", JsonPrimitive(server.name))
                put("tool", JsonPrimitive(remoteName))
                if (!isError && textSummary.isNotBlank()) {
                    put("content", JsonPrimitive(textSummary.take(40_000)))
                } else if (!isError) {
                    put("raw", result)
                }
            }.toString(),
            summary = "MCP ${server.name}/$remoteName",
        )
    }

    fun toAgentTool(server: McpServerConfig, descriptor: McpToolDescriptor): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = descriptor.qualifiedName,
            description = descriptor.description,
            parametersSchema = descriptor.inputSchema,
            readOnly = false,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult =
            callTool(server, descriptor.remoteName, arguments)
    }

    private suspend fun initializeSession(server: McpServerConfig) {
        rpcCall(
            server = server,
            method = "initialize",
            params = buildJsonObject {
                put("protocolVersion", JsonPrimitive("2025-03-26"))
                put("capabilities", buildJsonObject {})
                put(
                    "clientInfo",
                    buildJsonObject {
                        put("name", JsonPrimitive("Dalapp"))
                        put("version", JsonPrimitive("0.2.0"))
                    },
                )
            },
        )
        // Best-effort initialized notification
        runCatching {
            val payload = buildJsonObject {
                put("jsonrpc", JsonPrimitive("2.0"))
                put("method", JsonPrimitive("notifications/initialized"))
            }.toString()
            val req = buildPostRequest(server, payload)
            httpClient.newCall(req).execute().close()
        }
    }

    private suspend fun rpcCall(
        server: McpServerConfig,
        method: String,
        params: JsonObject,
    ): JsonObject {
        val reqId = idCounter.getAndIncrement()
        val payload = buildJsonObject {
            put("jsonrpc", JsonPrimitive("2.0"))
            put("id", JsonPrimitive(reqId))
            put("method", JsonPrimitive(method))
            put("params", params)
        }.toString()

        val httpReq = buildPostRequest(server, payload)
        httpClient.newCall(httpReq).execute().use { resp ->
            if (!resp.isSuccessful) throw McpFailure("MCP HTTP ${resp.code} ($method)")
            resp.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() }?.let { sid ->
                sessionIds[server.id] = sid
            }
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            val jsonObj = parseRpcResponseBody(resp.body.string(), contentType)
            if (jsonObj["error"] is JsonObject) throw McpFailure("MCP RPC error ($method)")
            return jsonObj["result"]?.jsonObject ?: buildJsonObject {}
        }
    }

    private fun buildPostRequest(server: McpServerConfig, body: String): Request {
        val builder = Request.Builder()
            .url(server.url.trim())
            .post(body.toRequestBody(MCP_JSON_MEDIA))
            .header("Accept", "application/json, text/event-stream")
        sessionIds[server.id]?.let { sid -> builder.header("Mcp-Session-Id", sid) }
        for ((k, v) in server.headers) {
            if (k.isNotBlank()) builder.header(k.trim(), v.trim())
        }
        return builder.build()
    }

    private suspend fun <T> mcpOperation(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpFailure) {
            throw e
        } catch (_: javax.net.ssl.SSLException) {
            throw McpFailure("MCP TLS connection failed")
        } catch (_: IOException) {
            throw McpFailure("MCP connection failed")
        } catch (_: IllegalArgumentException) {
            throw McpFailure("Invalid MCP configuration or response")
        } catch (_: IllegalStateException) {
            throw McpFailure("Invalid MCP configuration or response")
        }
    }

    companion object {
        internal fun slugify(name: String): String =
            name.lowercase().replace(Regex("""[^a-z0-9]+"""), "_").trim('_').ifBlank { "server" }

        internal fun parseRpcResponseBody(rawText: String, contentType: String): JsonObject {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return buildJsonObject {}
            if (contentType.contains("text/event-stream") || trimmed.startsWith("event:") || trimmed.startsWith("data:")) {
                val dataLines = trimmed.lineSequence()
                    .filter { it.startsWith("data:") }
                    .map { it.removePrefix("data:").trim() }
                    .filter { it.isNotEmpty() && it != "[DONE]" }
                    .toList()
                // Return the last JSON-RPC object with result or error
                for (candidate in dataLines.asReversed()) {
                    val elem: JsonElement? = runCatching { AgentJson.parseToJsonElement(candidate) }.getOrNull()
                    if (elem is JsonObject && (elem.containsKey("result") || elem.containsKey("error"))) {
                        return elem
                    }
                }
                val first = dataLines.lastOrNull()?.let { runCatching { AgentJson.parseToJsonElement(it).jsonObject }.getOrNull() }
                return first ?: buildJsonObject {}
            }
            return AgentJson.parseToJsonElement(trimmed).jsonObject
        }
    }
}
