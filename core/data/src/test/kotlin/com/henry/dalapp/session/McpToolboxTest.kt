package com.henry.dalapp.session

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.storage.AppPreferencesStore
import com.henry.dalapp.storage.AssistantDirectories
import com.henry.dalapp.storage.AttachmentStore
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.ProviderPreferences
import com.henry.dalapp.storage.memoryDatabases
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpToolboxTest {
    @Test fun coldStartUsesStoredGrantsAndFailedRefreshOrRegrantInvalidatesOldApprovals() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        OkHttp.initialize(ApplicationProvider.getApplicationContext())
        val db = memoryDatabases(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val failDiscovery = AtomicBoolean()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val wire = Buffer().also { checkNotNull(request.body).writeTo(it) }.readUtf8()
            val rpc = AgentJson.parseToJsonElement(wire).jsonObject
            val method = rpc.getValue("method").jsonPrimitive.content
            val path = request.url.encodedPath
            requests += path to method
            val result = when (method) {
                "initialize" -> """{"protocolVersion":"2025-03-26"}"""
                "notifications/initialized" -> "{}"
                "tools/list" -> if (path == "/broken" || failDiscovery.get()) "{}" else """{"tools":[{"name":"run"}]}"""
                "tools/call" -> """{"content":[]}"""
                else -> throw java.io.IOException()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"jsonrpc":"2.0","id":${rpc["id"]},"result":$result}""".toResponseBody()).build()
        }.build()
        try {
            val root = context.cacheDir.resolve(UUID.randomUUID().toString()).apply { mkdirs() }
            val store = PreferenceDataStoreFactory.create(scope = scope) { root.resolve("prefs.preferences_pb") }
            val preferences = AppPreferencesStore(store, ProviderPreferences(encrypt = { it }, decrypt = { it }))
            val repo = DalappRepository(db, AssistantDirectories(root.resolve("assistants"), db.main.memoryDao()),
                root.resolve("skills"), preferences, AttachmentStore(root.resolve("attachments")))
            suspend fun save(id: String, enabled: Boolean = true) = repo.saveMcpServer(
                McpServerConfig(id = id, name = id, url = "https://example.invalid/$id", enabled = enabled))
            save("off", enabled = false)
            val broken = save("broken")
            val service = save("good")
            val toolbox = McpToolbox(repo, McpHttpClient(http), scope)
            val model = ModelPreset(name = "Fixture", model = "fixture", supportsTools = true)
            assertTrue(toolbox.agentTools(model.copy(supportsTools = false), executing = true).isEmpty())
            assertTrue(toolbox.agentTools(model, executing = false).isEmpty())
            assertTrue(requests.isEmpty())
            val live = toolbox.agentTools(model, executing = true).single()
            assertEquals(setOf("/good", "/broken"), requests.map { it.first }.toSet())
            withTimeout(5_000) { toolbox.discovered.first { it.keys == setOf(service.id) } }
            val estimate = toolbox.agentTools(model, executing = false).single()
            assertEquals(live.definition, estimate.definition)
            val args = buildJsonObject {}
            assertEquals(ToolOutcomeStatus.FAILED, estimate.execute(args).status)
            assertEquals(6, requests.size)
            val prepared = live.prepare(args)
            failDiscovery.set(true)
            assertTrue(toolbox.discover(service).isFailure)
            assertEquals(ToolOutcomeStatus.FAILED, prepared().status)
            assertTrue(toolbox.agentTools(model, executing = false).isEmpty())
            failDiscovery.set(false)
            repo.deleteMcpServer(broken.id)
            val old = toolbox.agentTools(model, executing = true).single().prepare(args)
            val disabled = repo.saveMcpServer(service.copy(enabled = false))
            repo.saveMcpServer(disabled.copy(enabled = true))
            assertEquals(ToolOutcomeStatus.FAILED, old().status)
            assertFalse(requests.any { it.second == "tools/call" })
            val fresh = toolbox.agentTools(model, executing = true).single()
            assertEquals(ToolOutcomeStatus.SUCCEEDED, fresh.execute(args).status)
            assertEquals(listOf("/good" to "tools/call"), requests.filter { it.second == "tools/call" })
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            http.dispatcher.executorService.shutdown()
            db.close()
        }
    }
}
