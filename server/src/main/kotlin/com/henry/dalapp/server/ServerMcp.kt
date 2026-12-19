package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface ServerMcpFactory { fun open(config: McpServerConfig): ServerMcpSession }
internal interface ServerMcpSession : AutoCloseable {
    suspend fun tools(): List<AgentTool>
}

internal object TlsServerMcpFactory : ServerMcpFactory {
    override fun open(config: McpServerConfig): ServerMcpSession {
        require(validMcp(config))
        val closed = AtomicBoolean(false)
        val dispatcher = Dispatcher()
        val http = OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                if (closed.get()) throw IOException("MCP connection closed")
                val response = chain.proceed(chain.request())
                try {
                    if (response.peekBody(MAX_MCP_RESPONSE + 1).contentLength() > MAX_MCP_RESPONSE) {
                        throw IOException("MCP response limit exceeded")
                    }
                    response
                } catch (failure: Exception) {
                    response.close()
                    throw failure
                }
            }
            .build()
        val client = McpHttpClient(http)
        return object : ServerMcpSession {
            override suspend fun tools(): List<AgentTool> {
                return client.discoverTools(config).asSequence()
                    .filter { it.qualifiedName.matches(toolName) }
                    .take(MAX_MCP_TOOLS)
                    .map { descriptor ->
                        val delegate = client.toAgentTool(config, descriptor)
                        // Preserve the shared tool call schema and ASK/AUTO decision. Transport errors
                        // may mean the remote tool ran; don't log or relay exceptions or auto-retry.
                        object : AgentTool {
                            override val definition = delegate.definition
                            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                                currentCoroutineContext().ensureActive()
                                if (closed.get()) return ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"ok":false}""")
                                return try { delegate.execute(arguments) }
                                catch (cancel: CancellationException) { throw cancel }
                                catch (_: Exception) {
                                    currentCoroutineContext().ensureActive()
                                    ToolExecutionResult(ToolOutcomeStatus.UNCONFIRMED, """{"ok":false,"status":"unconfirmed"}""")
                                }
                            }
                        }
                    }.toList()
            }

            override fun close() {
                closed.set(true)
                dispatcher.cancelAll()
                http.connectionPool.evictAll()
            }
        }
    }

    private val toolName = Regex("mcp__[A-Za-z0-9_-]{1,59}")
    private const val MAX_MCP_TOOLS = 64
    private const val MAX_MCP_RESPONSE = 2L * 1024L * 1024L
}

private val reservedHeaders = setOf(
    "host", "accept", "content-length", "content-type", "transfer-encoding", "connection",
    "upgrade", "te", "trailer", "proxy-authorization", "proxy-authenticate", "mcp-session-id",
)

internal fun validMcp(config: McpServerConfig): Boolean {
    val parsed = config.url.trim().toHttpUrlOrNull() ?: return false
    if (!parsed.isHttps || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.fragment != null ||
        config.name.isBlank() || config.name.length > 128 || config.name.any(Char::isISOControl) ||
        config.headers.size > 32) return false
    val names = config.headers.keys.map { it.trim().lowercase() }
    if (names.toSet().size != names.size || names.any { it in reservedHeaders }) return false
    return try {
        val validated = Headers.Builder()
        for ((name, value) in config.headers) {
            if (value.length > 8_192) return false
            validated.add(name.trim(), value)
        }
        true
    } catch (_: IllegalArgumentException) { false }
}
