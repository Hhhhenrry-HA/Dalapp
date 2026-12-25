package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private class McpFailure(message: String) : IOException(message)
private val MCP_JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
private const val MAX_RESPONSE = 2L * 1024 * 1024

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
) {
    fun definition() = ToolDefinition(name = qualifiedName, description = description, parametersSchema = inputSchema, readOnly = false)
}

const val MCP_HTTP_PREFIX = "mcp__"
const val MCP_SSH_PREFIX = "mcp_ssh__"
fun isMcpTool(name: String) = name.startsWith(MCP_HTTP_PREFIX) || name.startsWith(MCP_SSH_PREFIX)

/** Display names are not identities. Keep routing stable through truncation, equal slugs and catalog reordering. */
private fun qualifiedToolName(prefix: String, id: String, name: String, remote: String): String {
    val key = "${id.length}:$id$remote".encodeToByteArray().sha256().take(16)
    val service = McpHttpClient.slugify(name).take(12)
    val action = remote.replace(Regex("[^A-Za-z0-9_-]"), "_")
    return "$prefix${service}__$action".take(64 - key.length - 2) + "__$key"
}

/** Both transports expose the same service-supplied schema and receipt. */
fun mcpDescriptors(id: String, name: String, tools: JsonArray, prefix: String = MCP_HTTP_PREFIX): List<McpToolDescriptor> {
    val names = mutableSetOf<String>()
    // A short remote name can expand into a much larger qualified name and repeated service label.
    // Bound the complete HTTP catalog as well as the decoded response. Never hide an arbitrary tail.
    var bytes = 2L // JSON array brackets
    return tools.mapIndexed { index, item ->
        val obj = item.jsonObject
        val remote = obj["name"]?.jsonPrimitive?.takeIf { it.isString }?.content.orEmpty()
        require(McpEndpoint.validName(remote) && names.add(remote))
        val description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val descriptor = McpToolDescriptor(id, name, remote, qualifiedToolName(prefix, id, name, remote), "[MCP:$name] $description".trim(),
            obj["inputSchema"]?.jsonObject ?: buildJsonObject { put("type", "object") })
        if (prefix == MCP_HTTP_PREFIX) {
            bytes += AgentJson.encodeToString(ToolDefinition.serializer(), descriptor.definition()).encodeToByteArray().size
            if (index != 0) bytes++
            if (bytes > MAX_RESPONSE) throw McpFailure("MCP 工具目录过大，请减少服务返回的工具或缩短工具说明。")
        }
        descriptor
    }
}

fun mcpReceipt(server: String, remoteName: String, result: JsonObject): ToolExecutionResult {
    val isError = result["isError"]?.jsonPrimitive?.booleanOrNull == true
    val blocks = result["content"]?.jsonArray
    require(isError || blocks != null || result["structuredContent"] is JsonObject)
    val text = blocks?.mapNotNull { block ->
        val obj = block.jsonObject
        obj["text"]?.jsonPrimitive?.contentOrNull ?: obj["data"]?.jsonPrimitive?.contentOrNull
    }?.joinToString("\n").orEmpty()
    return ToolExecutionResult(
        status = if (isError) ToolOutcomeStatus.FAILED else ToolOutcomeStatus.SUCCEEDED,
        contentJson = buildJsonObject {
            put("ok", !isError)
            put("server", server)
            put("tool", remoteName)
            if (!isError && text.isNotBlank()) put("content", text.take(40_000))
            else if (!isError) put("raw", result)
        }.toString(),
        summary = "MCP $server/$remoteName",
    )
}

private fun deniedMcp() = ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"ok":false}""")

/** Context estimates can reuse definitions, never the session or the right to call it. */
fun ToolDefinition.mcpEstimate(): AgentTool = object : AgentTool {
    override val definition = this@mcpEstimate
    override suspend fun execute(arguments: JsonObject) = deniedMcp()
}

class McpHttpCatalog internal constructor(
    val server: McpServerConfig,
    val descriptors: List<McpToolDescriptor>,
    private val call: suspend (String, JsonObject) -> ToolExecutionResult,
) {
    fun agentTools(current: suspend () -> Boolean): List<AgentTool> = descriptors.map { descriptor ->
        object : AgentTool {
            override val definition = descriptor.definition()
            override suspend fun prepare(arguments: JsonObject): PreparedTool {
                val target = buildJsonObject {
                    put("server", server.name)
                    put("host", checkNotNull(McpEndpoint.host(server.url)))
                    put("tool", descriptor.remoteName)
                }
                return PreparedTool(target) {
                    try { call(descriptor.remoteName, arguments) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        ToolExecutionResult(ToolOutcomeStatus.UNCONFIRMED, """{"ok":false,"status":"unconfirmed"}""")
                    }
                }.beforeDispatch(deniedMcp()) {
                    currentCoroutineContext().ensureActive()
                    server.enabled && descriptor.serverId == server.id && current()
                }
            }

            override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()
        }
    }
}

/** Streamable HTTP, including text/event-stream responses to POST. No legacy GET endpoint discovery. */
class McpHttpClient(
    httpClient: OkHttpClient = com.henry.dalapp.network.NetworkRoute.httpBuilder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS).callTimeout(65, TimeUnit.SECONDS).build(),
) {
    private val httpClient = httpClient.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()
    private val ids = AtomicInteger(1)
    private class Session(val server: McpServerConfig, var token: String? = null, var version: String? = null)

    /** The directory and its transport session have one lifetime. Even a concurrent probe of the
     * same ID cannot replace the credentials or session used by an approved tool. */
    suspend fun discoverTools(server: McpServerConfig, current: suspend () -> Boolean = { true }): McpHttpCatalog = mcpOperation {
        if (!McpEndpoint.valid(server)) throw McpFailure("请检查 MCP 服务地址和请求头")
        val session = Session(server.copy(headers = server.headers.toMap()))
        suspend fun discover(method: String, params: JsonObject?): JsonObject {
            if (!current()) throw McpFailure("服务已更改，请重新连接")
            return post(session, method, params)
        }
        val initialized = discover("initialize", buildJsonObject {
            put("protocolVersion", "2025-03-26")
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") { put("name", "Dalapp"); put("version", "0.2.0") }
        })
        session.version = initialized["protocolVersion"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it in setOf("2025-03-26", "2025-06-18", "2025-11-25") }
            ?: throw McpFailure("服务未确认支持的 MCP 协议版本，请检查端点")
        discover("notifications/initialized", null)
        val result = discover("tools/list", buildJsonObject {})
        val descriptors = mcpDescriptors(server.id, server.name, result.getValue("tools").jsonArray)
        if (!current()) throw McpFailure("服务已更改，请重新连接")
        McpHttpCatalog(session.server, descriptors) { remote, arguments ->
            val response = post(session, "tools/call", buildJsonObject {
                put("name", remote)
                put("arguments", arguments)
            })
            mcpReceipt(server.name, remote, response)
        }
    }

    private suspend fun post(session: Session, method: String, params: JsonObject?): JsonObject {
        val id = params?.let { ids.getAndIncrement() }
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            if (id != null) put("id", id)
            if (params != null) put("params", params)
        }.toString()
        val builder = Request.Builder().url(session.server.url).post(OneShotRequestBody(body.toRequestBody(MCP_JSON_MEDIA)))
            .header("Accept", "application/json, text/event-stream")
        session.token?.let { builder.header("Mcp-Session-Id", it) }
        session.version?.let { builder.header("MCP-Protocol-Version", it) }
        for ((key, value) in session.server.headers) builder.header(key, value)
        currentCoroutineContext().ensureActive()
        val call = httpClient.newCall(builder.build())
        return suspendCancellableCoroutine { pending ->
            pending.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = pending.resumeWith(Result.failure(e))
                override fun onResponse(call: Call, response: Response) {
                    pending.resumeWith(runCatching { response.use { resp ->
                        if (!resp.isSuccessful) throw McpFailure("MCP HTTP ${resp.code} ($method)")
                        if (id == null) return@use buildJsonObject {}
                        if (method == "initialize") {
                            session.token = resp.header("Mcp-Session-Id")?.also { token ->
                                require(token.length in 1..1024 && token.all { it in '!'..'~' })
                            }
                        }
                        val type = resp.header("Content-Type").orEmpty().lowercase()
                        val source = resp.body.source()
                        val rpc = if (type.startsWith("text/event-stream")) {
                            var remaining = MAX_RESPONSE
                            readEvents(id) {
                                if (source.exhausted()) null else {
                                    val end = source.indexOf('\n'.code.toByte(), 0L, remaining)
                                    if (end < 0) throw McpFailure("MCP 事件过大或不完整")
                                    remaining -= end + 1
                                    source.readUtf8(end + 1).removeSuffix("\n").removeSuffix("\r")
                                }
                            }
                        } else {
                            if (source.request(MAX_RESPONSE + 1)) throw McpFailure("MCP 响应过大")
                            parseRpcResponseBody(source.readUtf8(), type)
                        }
                        require(rpc["jsonrpc"] == JsonPrimitive("2.0") && rpc["id"] == JsonPrimitive(id))
                        if (rpc["error"] != null) throw McpFailure("MCP RPC error ($method)")
                        rpc["result"] as? JsonObject ?: throw McpFailure("MCP 服务未返回结果")
                    } })
                }
            })
        }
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
        } catch (_: Exception) {
            throw McpFailure("请检查 MCP 配置和服务响应。需要 Streamable HTTP 端点。")
        }
    }

    companion object {
        internal fun slugify(name: String): String =
            name.lowercase().replace(Regex("""[^a-z0-9]+"""), "_").trim('_').ifBlank { "server" }

        internal fun parseRpcResponseBody(rawText: String, contentType: String): JsonObject {
            if (!contentType.contains("text/event-stream")) return AgentJson.parseToJsonElement(rawText).jsonObject
            val lines = rawText.lineSequence().iterator()
            return readEvents(null) { if (lines.hasNext()) lines.next() else null }
        }

        private fun readEvents(id: Int?, next: () -> String?): JsonObject {
            val data = StringBuilder()
            while (true) {
                val line = next()
                if (line.isNullOrEmpty()) {
                    if (data.isNotEmpty()) {
                        val obj = AgentJson.parseToJsonElement(data.toString()).jsonObject
                        if ((id == null || obj["id"] == JsonPrimitive(id)) && ("result" in obj || "error" in obj)) return obj
                        data.clear()
                    }
                    if (line == null) throw McpFailure("MCP 事件流未返回对应结果")
                } else if (line.startsWith("data:")) data.appendLine(line.drop(5).trimStart())
            }
        }
    }
}
