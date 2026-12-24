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
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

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
    private val unavailable = MutableStateFlow(false)
    val rulesUnavailable = unavailable.asStateFlow()
    // Shared by browser preflight and admission. Never read the APK assets on the UI thread.
    private val chinaRules = lazy {
        try { ChinaRules.load(app) } catch (_: Exception) {
            unavailable.value = true
            null
        }
    }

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
        gateway = if (next.enabled) try {
            val rules = chinaRules.takeIf { next.domesticDirect && next.selected != null }
            ProxyGateway(app, next.selected, rules, ::learnRealityPq)
        } catch (_: IOException) { null } catch (_: SecurityException) { null } else null
        val active = gateway
        val address = active?.address ?: if (next.enabled) InetSocketAddress("127.0.0.1", 0) else null
        NetworkRoute.install(address, active?.split?.let { it::browserDns }, active?.let { it::directSetupMillis }) {
            active?.startupMillis ?: 0
        }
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
                val switched = next.requiresRouteSwitch(before)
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

    suspend fun setDomesticDirect(value: Boolean) {
        if (value) {
            val rules = withContext(Dispatchers.IO) { chinaRules.value }
            if (rules == null) return // The persistent warning remains visible beside the disabled switch.
        }
        change {
            if (!it.enabled || it.selected == null) fail(R.string.net_select_first)
            it.copy(domesticDirect = value)
        }
    }

    suspend fun select(id: String) = change { state ->
        if (state.nodes.none { it.id == id }) fail(R.string.net_select_first)
        state.copy(selectedId = id)
    }

    suspend fun removeSource(id: String) = change { state ->
        state.replace(id, emptyList()).copy(sources = state.sources.filterNot { it.id == id })
    }

    suspend fun add(name: String, input: String) = withContext(Dispatchers.IO) {
        val text = input.trim()
        val url = try {
            require(text.length <= MAX_NETWORK_INPUT_CHARS)
            subscriptionUrl(text)
        } catch (_: Exception) { fail(R.string.net_import_error) }
        // The download can itself be the first client of the gateway. Its handshake must be
        // able to acquire the state lock and merge the learned mode before the import commits.
        val contents = url?.let(::download) ?: text
        val id = UUID.randomUUID().toString()
        change { state ->
            val (imported, skipped) = parseNodes(id, contents)
            val label = name.trim().take(128).ifEmpty { url?.toHttpUrlOrNull()?.host ?: imported.first().name }
            val nodes = if (url == null && imported.size == 1) listOf(imported.single().copy(name = label)) else imported
            val source = NetworkSource(id, label, url)
            state.replace(id, nodes).copy(sources = state.sources + source, skippedNodes = skipped)
        }
    }

    suspend fun editNode(original: NetworkNode, name: String, fields: Map<NodeField, String>, link: String?) = change { state ->
        val source = state.sources.singleOrNull { it.id == original.sourceId } ?: fail(R.string.network_edit_stale)
        if (state.nodes.none { it.id == original.id && it.name == original.name }) fail(R.string.network_edit_stale)
        val target = if (source.subscription) UUID.randomUUID().toString() else source.id
        val edited = try {
            original.edited(target, name.trim(), fields, link)
        } catch (_: Exception) { fail(if (link == null) R.string.network_edit_invalid else R.string.network_edit_one_node) }
        if (edited.id != original.id && state.nodes.any { it.id == edited.id }) fail(R.string.network_edit_duplicate)
        state.editNode(original, edited)
    }

    suspend fun editSource(original: NetworkSource, name: String, address: String?) = withContext(Dispatchers.IO) {
        val url = address?.trim()
        val updated = original.copy(name = name.trim(), url = url)
        if (original.subscription != updated.subscription || updated.name.length !in 1..256) fail(R.string.network_edit_invalid)
        val contents = if (url == original.url) null else {
            val valid = try { url?.let(::httpsSubscriptionAddress) } catch (_: Exception) { null }
            download(valid ?: fail(R.string.network_edit_url_invalid))
        }
        saveSource(original, updated, contents)
    }

    suspend fun refresh(id: String) = withContext(Dispatchers.IO) {
        val source = current.value.sources.singleOrNull { it.id == id } ?: fail(R.string.net_import_error)
        val contents = download(source.url ?: fail(R.string.net_import_error))
        saveSource(source, source, contents)
    }

    private suspend fun saveSource(original: NetworkSource, updated: NetworkSource, contents: String?) = change { state ->
        if (original !in state.sources) fail(R.string.network_edit_stale)
        state.editSource(original, updated, contents?.let { parseNodes(original.id, it) })
    }

    private val client by lazy {
        NetworkRoute.httpBuilder().callTimeout(20, TimeUnit.SECONDS).followSslRedirects(false)
            .retryOnConnectionFailure(false).build()
    }

    private fun download(url: String): String {
        try {
            val request = Request.Builder().url(url).header("User-Agent", "Clash.Meta").build()
            return NetworkRoute.newCall(client, request).execute().use { response ->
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
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { fail(R.string.net_subscription_error) }
    }

    private suspend fun learnRealityPq(owner: ProxyGateway, expected: NetworkNode, mode: Boolean): Boolean {
        val updated = lock.withLock {
            currentCoroutineContext().ensureActive()
            val state = current.value
            if (gateway !== owner) return false
            val next = state.learnRealityPq(expected, mode) ?: return false
            if (next === state) return true
            current.value = try {
                store.save(next)
                next
            } catch (_: Exception) {
                // A known-good mode is still usable in memory if the device cannot save it.
                next.copy(error = state.error ?: app.getString(R.string.net_mode_save_error))
            }
            checkNotNull(next.selected)
        }
        // Retuning is not a route change. Closing the old idle CLI may block, so do it outside the lock.
        owner.retune(updated)
        return true
    }

    suspend fun test(): Long = withContext(Dispatchers.IO) {
        val (owner, node) = lock.withLock {
            val state = current.value
            val selected = state.selected ?: fail(R.string.net_select_first)
            if (!state.enabled) fail(R.string.net_select_first)
            (gateway ?: fail(R.string.net_gateway_error)) to selected
        }
        fun online() = app.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null
        if (!online()) fail(R.string.net_offline)
        val start = SystemClock.elapsedRealtime()
        var timedOut = false
        val passed = try {
            if (needsRealityProbe(node)) {
                // The first mode uses the imported default. Its 204 already is the user's test.
                owner.negotiate(node) != null
            } else {
                val currentWorks = try { testGateway(owner.address) }
                    catch (_: java.io.InterruptedIOException) { timedOut = true; false }
                    catch (_: IOException) { false }
                currentWorks || canLearnRealityPq(node) && owner.negotiate(node) != null
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            fail(R.string.net_test_changed)
        } catch (_: IOException) { false }
        lock.withLock {
            if (gateway !== owner || current.value.selectedId != node.id) fail(R.string.net_test_changed)
        }
        if (!passed) fail(when {
            !online() -> R.string.net_offline
            hasNonChromeRealityFingerprint(node) -> R.string.net_reality_fingerprint
            timedOut -> R.string.net_test_timeout
            else -> R.string.net_test_error
        })
        SystemClock.elapsedRealtime() - start
    }
}

/** Mixed inputs reserve a bare authority with an explicit port for the HTTPS proxy share format. */
internal fun subscriptionUrl(input: String): String? {
    if (input.any { it == '\r' || it == '\n' } || !input.startsWith("https://", true)) return null
    val uri = URI(input)
    if (uri.port >= 0 && uri.rawPath.orEmpty() in setOf("", "/") && uri.rawQuery == null) return null
    return httpsSubscriptionAddress(input, uri)
}

/** The explicit subscription field has no node ambiguity, but must never fetch user info. */
internal fun httpsSubscriptionAddress(input: String): String = httpsSubscriptionAddress(input, URI(input))

private fun httpsSubscriptionAddress(input: String, uri: URI): String {
    val authority = requireNotNull(uri.rawAuthority)
    require(input.length <= MAX_NETWORK_INPUT_CHARS && uri.scheme.equals("https", ignoreCase = true) &&
        '@' !in authority && !authority.endsWith(':'))
    val url = requireNotNull(input.toHttpUrlOrNull())
    require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
    return input
}
