package com.henry.dalapp.network

import android.app.Application
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.henry.dalapp.R
import com.henry.dalapp.retireDshNetworkPages
import com.henry.dalapp.feature.chat.browser.retireNetworkPages
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val NETWORK_TEST_URL = "https://www.gstatic.com/generate_204"

internal object NetworkManager {
    private lateinit var app: Application
    private lateinit var store: NetworkStore
    private val current = MutableStateFlow(NetworkState())
    val state = current.asStateFlow()
    private val lock = Mutex()
    private var gateway: ProxyGateway? = null
    private var generation = 0L
    private var unreadable = false
    val webReady = NetworkRoute.webReady.asStateFlow()

    fun initialize(application: Application) {
        app = application
        store = NetworkStore(app)
        // Restore before the graph constructs clients or dispatches any scheduled work.
        val saved = try { store.read() } catch (_: Exception) {
            unreadable = true
            NetworkState(enabled = true, error = app.getString(R.string.net_restore_error))
        }
        if (saved.enabled) applyRoute(saved, coldStart = true) else current.value = saved
    }

    private fun applyRoute(next: NetworkState, coldStart: Boolean = false) {
        val token = ++generation
        NetworkRoute.webReady.value = false
        var retired = true
        if (!coldStart) {
            for (retire in listOf(::retireDshNetworkPages, ::retireNetworkPages)) {
                try { retire() } catch (_: RuntimeException) { retired = false }
            }
        }
        gateway = if (next.enabled) try { ProxyGateway(app, next.selected) }
            catch (_: IOException) { null } catch (_: SecurityException) { null } else null
        val address = gateway?.address ?: if (next.enabled) InetSocketAddress("127.0.0.1", 0) else null
        NetworkRoute.install(address)
        val problem = when {
            next.enabled && gateway == null -> R.string.net_gateway_error
            !retired -> R.string.net_retire_error
            else -> null
        }
        current.value = if (problem == null) next else next.copy(error = next.error ?: app.getString(problem))
        fun done() {
            if (token == generation && problem == null) NetworkRoute.webReady.value = true
        }
        try {
            if (next.enabled && gateway == null) return
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                if (next.enabled) throw UnsupportedOperationException()
                done()
                return
            }
            val controller = ProxyController.getInstance()
            val executor = androidx.core.content.ContextCompat.getMainExecutor(app)
            if (address == null) controller.clearProxyOverride(executor, ::done)
            else controller.setProxyOverride(ProxyConfig.Builder()
                .addProxyRule("http://${address.hostString}:${address.port}").build(), executor, ::done)
        } catch (_: Exception) {
            current.value = next.copy(error = next.error ?: app.getString(R.string.net_web_error))
        }
    }

    private class Problem(message: String) : IOException(message)
    private fun fail(id: Int): Nothing = throw Problem(app.getString(id))

    private suspend fun change(edit: (NetworkState) -> NetworkState) = withContext(Dispatchers.IO) {
        lock.withLock {
            val before = current.value
            val next = try { edit(before.copy(skippedNodes = 0)) } catch (e: Problem) { throw e }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { fail(R.string.net_import_error) }
            if (unreadable && next.enabled) fail(R.string.net_restore_error)
            ensureActive()
            withContext(NonCancellable) {
                try { store.save(next) } catch (_: Exception) { fail(R.string.net_save_error) }
                unreadable = false
                val switched = next.enabled != before.enabled || next.enabled && next.selectedId != before.selectedId
                if (switched) {
                    val previous = withContext(Dispatchers.Main.immediate) {
                        val old = gateway
                        applyRoute(next.copy(error = null))
                        old
                    }
                    // Never wait for the native child on the main thread.
                    previous?.close()
                } else current.value = next
                Unit
            }
        }
    }

    suspend fun enable(value: Boolean) = change {
        if (value && it.selected == null) fail(R.string.net_select_first)
        it.copy(enabled = value)
    }

    suspend fun select(id: String) = change { state ->
        if (state.nodes.none { it.id == id }) fail(R.string.net_select_first)
        state.copy(selectedId = id)
    }

    suspend fun removeSource(id: String) = change { state ->
        state.replace(id, emptyList()).copy(sources = state.sources.filterNot { it.id == id })
    }

    suspend fun add(name: String, input: String) = change { state ->
        val text = input.trim()
        require(text.length <= MAX_NETWORK_INPUT_CHARS)
        val id = UUID.randomUUID().toString()
        val url = subscriptionUrl(text)
        val (imported, skipped) = parseNodes(id, url?.let(::download) ?: text)
        val label = name.trim().take(128).ifEmpty { url?.toHttpUrlOrNull()?.host ?: imported.first().name }
        val nodes = if (url == null && imported.size == 1) listOf(imported.single().copy(name = label)) else imported
        val source = NetworkSource(id, label, url)
        state.replace(id, nodes).copy(sources = state.sources + source, skippedNodes = skipped)
    }

    suspend fun refresh(id: String) = change { state ->
        val url = state.sources.single { it.id == id }.url ?: fail(R.string.net_import_error)
        val (nodes, skipped) = parseNodes(id, download(url))
        state.replace(id, nodes).copy(skippedNodes = skipped)
    }

    private val client by lazy {
        NetworkRoute.httpBuilder().callTimeout(20, TimeUnit.SECONDS).followSslRedirects(false)
            .retryOnConnectionFailure(false).build()
    }

    private fun download(url: String): String {
        val request = Request.Builder().url(url).header("User-Agent", "Clash.Meta").build()
        try {
            return client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) fail(R.string.net_subscription_error)
                response.body.charStream().use { reader ->
                    val text = StringBuilder()
                    val buffer = CharArray(8192)
                    while (true) {
                        val size = reader.read(buffer)
                        if (size < 0) break
                        if (text.length + size > MAX_NETWORK_INPUT_CHARS) fail(R.string.net_import_error)
                        text.append(buffer, 0, size)
                    }
                    text.toString()
                }
            }
        } catch (e: Problem) { throw e }
        catch (_: IOException) { fail(R.string.net_subscription_error) }
    }

    suspend fun test(): Long = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!current.value.enabled || current.value.selected == null) fail(R.string.net_select_first)
            if (app.getSystemService(ConnectivityManager::class.java)?.activeNetwork == null) fail(R.string.net_offline)
            val start = SystemClock.elapsedRealtime()
            val request = Request.Builder().url(NETWORK_TEST_URL).build()
            try {
                client.newBuilder().followRedirects(false).build().newCall(request).execute().use {
                    if (it.code != 204) fail(R.string.net_test_error)
                }
                SystemClock.elapsedRealtime() - start
            } catch (e: Problem) { throw e }
            catch (_: SocketTimeoutException) { fail(R.string.net_test_timeout) }
            catch (_: java.io.InterruptedIOException) { fail(R.string.net_test_timeout) }
            catch (_: Exception) { fail(R.string.net_test_error) }
        }
    }
}

/** A bare authority with an explicit port is a proxy, not a URL to fetch with its credentials. */
internal fun subscriptionUrl(input: String): String? {
    if (input.contains('\n') || !input.startsWith("https://", true)) return null
    val uri = URI(input)
    if (uri.port >= 0 && uri.path.orEmpty() in setOf("", "/") && uri.rawQuery == null) return null
    require(uri.rawUserInfo == null && input.toHttpUrlOrNull() != null)
    return input
}
