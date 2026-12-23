package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.agent.McpServerConfig
import okhttp3.Dispatcher
import com.henry.dalapp.agent.McpEndpoint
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
                // McpHttpClient enforces the decoded byte limit while reading JSON or complete SSE events.
                chain.proceed(chain.request())
            }
            .build()
        val client = McpHttpClient(http)
        return object : ServerMcpSession {
            override suspend fun tools(): List<AgentTool> {
                return client.discoverTools(config).asSequence()
                    .filter { it.qualifiedName.matches(toolName) }
                    .take(MAX_MCP_TOOLS)
                    .map { descriptor -> client.toAgentTool(config, descriptor) { !closed.get() } }.toList()
            }

            override fun close() {
                closed.set(true)
                dispatcher.cancelAll()
                dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    private val toolName = Regex("mcp__[A-Za-z0-9_-]{1,59}")
    private const val MAX_MCP_TOOLS = 64
}

internal fun validMcp(config: McpServerConfig): Boolean =
    config.url.startsWith("https://", ignoreCase = true) && McpEndpoint.valid(config)
