package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.McpEndpoint
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.mcpEstimate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface ServerMcpFactory { fun open(config: McpServerConfig): ServerMcpSession }
internal interface ServerMcpSession : AutoCloseable {
    suspend fun tools(current: () -> Boolean): List<AgentTool>
}

internal class ServerMcp(
    private val factory: ServerMcpFactory,
    private val grants: () -> Map<String, Revision<McpServerConfig>>,
) {
    // The sharing snapshot owns each grant. Replacing it also drops its estimate; no session,
    // transport or credentials are kept alive by a context read.
    private val estimates = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Revision<McpServerConfig>, List<ToolDefinition>>()
    )

    suspend fun tools(
        model: ModelPreset, executing: Boolean, admitted: Map<String, Revision<McpServerConfig>>,
        sessions: MutableList<ServerMcpSession>,
    ): List<AgentTool> {
        if (!model.supportsTools) return emptyList()
        val run = currentCoroutineContext().job
        return admitted.values.flatMap { grant ->
            val server = grant.item?.takeIf { it.enabled } ?: return@flatMap emptyList()
            run.ensureActive()
            fun current() = run.isActive && grants()[server.id] == grant
            if (!current()) return@flatMap emptyList()
            if (!executing) return@flatMap estimates[grant].orEmpty().map { it.mcpEstimate() }
            try {
                val session = factory.open(server).also(sessions::add)
                val tools = session.tools(::current)
                run.ensureActive()
                if (!current()) return@flatMap emptyList()
                estimates[grant] = tools.map { it.definition }
                tools
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                run.ensureActive()
                estimates.remove(grant)
                emptyList() // A failed connection or discovery must not remove other services.
            }
        }
    }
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
            override suspend fun tools(current: () -> Boolean): List<AgentTool> {
                fun authorized() = !closed.get() && current()
                return client.discoverTools(config) { authorized() }.agentTools { authorized() }
            }

            override fun close() {
                closed.set(true)
                dispatcher.cancelAll()
                dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }
}

internal fun validMcp(config: McpServerConfig): Boolean =
    config.url.startsWith("https://", ignoreCase = true) && McpEndpoint.valid(config)
