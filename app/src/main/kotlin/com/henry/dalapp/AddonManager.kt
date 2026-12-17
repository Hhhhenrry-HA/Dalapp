package com.henry.dalapp

import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.io.IOException
import java.util.UUID

internal fun Addon.available(version: String, bundle: BundleState?) = compatible(version) && bundle == null
internal fun checkChange(result: JsonElement, action: AddonAction, version: String, installed: BundleState?): Int {
    return when (result.jsonObject["application"]?.jsonPrimitive?.content) {
        "restart-required" -> R.string.addon_restart
        "cancelled" -> R.string.addon_cancelled
        "applied" -> {
            val ok = when (action) {
                AddonAction.INSTALL -> installed?.version == version && installed.enabled && !installed.broken
                AddonAction.UPDATE -> installed?.version == version && !installed.broken
                AddonAction.ENABLE -> installed?.enabled == true && !installed.broken
                AddonAction.DISABLE -> installed?.enabled == false
                AddonAction.REMOVE -> installed == null
            }
            if (ok) R.string.addon_done else R.string.addon_check_failed
        }
        else -> R.string.addon_refused
    }
}

// One instance per logged-in WebView. The server owns the inventory and activation state.
internal class AddonManager(
    private val scope: CoroutineScope, private val store: WebDeviceStore, private val device: WebDevice,
    private val remote: AddonRemote, private val builtIn: AddonCatalog,
) {
    val version = remote.version
    var address by mutableStateOf(device.catalog ?: AddonSource.default(device.root)); private set
    val source get() = AddonSource.validate(address, device.root)
    var catalog by mutableStateOf(builtIn); private set
    var inventory by mutableStateOf<Map<String, BundleState>>(emptyMap()); private set
    var selected by mutableStateOf(emptySet<String>()); private set
    var shown by mutableStateOf(false); private set
    var checking by mutableStateOf(false); private set
    var problem by mutableIntStateOf(0); private set
    var sourceProblem by mutableStateOf(false); private set
    var active by mutableStateOf<Addon?>(null); private set
    var step by mutableIntStateOf(0); private set
    var total by mutableIntStateOf(0); private set
    var installing by mutableStateOf(false); private set
    var stopping by mutableStateOf(false); private set
    private var requestId by mutableStateOf(device.pendingInstall)
    private var decision by mutableStateOf(device.maintenance)
    private val currentDecision get() = decision?.takeIf { it.source == source?.toString() }
    val authorized get() = currentDecision?.allowed == true
    var consent by mutableStateOf(false); private set
    var optional by mutableStateOf(false); private set
    val core get() = catalog.plugins.filter { it.coreComponent }
    val extras get() = catalog.plugins.filterNot { it.coreComponent }
    private var dismissedCompatibility by mutableStateOf(device.dismissedCompatibility)
    private val compatibilityKey get() = "$version|$source"
    val unmatched get() = core.isNotEmpty() && core.none { it.compatible(version) }
    val canAuthorize get() = canInstall && core.any { it.compatible(version) }
    val needsAttention get() = !busy && (problem != 0 || sourceProblem || source == null ||
        core.any { !healthy(it) } || outcomes.values.any { it != R.string.addon_done })
    fun needsUpdate(p: Addon) = p.compatible(version) && p.isNewerThan(inventory[p.name]?.version)
    fun canUpdate(p: Addon): Boolean {
        val b = inventory[p.name] ?: return false
        val url = source ?: return false
        return !sourceProblem && !b.locked && needsUpdate(p) && (b.update == "registry" || b.removable && p.ownsArchive(b, url))
    }
    val repairable get() = source?.let { url -> core.any {
        it.plan(version, inventory[it.name], url, currentDecision, true) != null
    } } == true
    fun healthy(p: Addon): Boolean {
        val b = inventory[p.name] ?: return false
        return b.enabled && !b.broken && p.compatible(version) && !needsUpdate(p)
    }
    var reloadAvailable by mutableStateOf(false); private set
    val outcomes = mutableStateMapOf<String, Int>()
    val busy get() = checking || active != null
    val canInstall get() = source != null && !sourceProblem && !busy && problem == 0
    // Only coalesce a brief detour to the chooser on this same live page.
    // A fresh document, unresolved authorization or install always gets a check.
    private var checkedPage: Int? = null
    private var checkedAt = 0L
    fun onVisible(page: Int) {
        if (requestId == null && currentDecision != null && !sourceProblem && problem == 0 &&
            page == checkedPage && android.os.SystemClock.elapsedRealtime() - checkedAt < 60_000L) return
        refresh(false, page = page)
    }
    private val names get() = catalog.plugins.map { it.name }

    private fun failure(error: Exception): Int = when (error) {
        is CancellationException -> throw error
        is AddonFailure -> error.messageId
        is IOException -> R.string.addon_download_failed
        else -> R.string.addon_check_failed
    }
    private suspend fun pending(id: String?) {
        store.changeDevice(device.root) { it.copy(pendingInstall = id) }
        requestId = id
    }
    private suspend fun reload() { inventory = remote.inventory(names) }
    fun open(optional: Boolean) {
        this.optional = optional
        consent = false
        shown = true
        if (!busy) refresh(true)
    }
    fun requestConsent() {
        if (!canAuthorize) return
        optional = false
        consent = true
        shown = true
    }
    private suspend fun saveDecision(value: Maintenance) {
        store.changeDevice(device.root) { it.copy(maintenance = value) }
        decision = value
    }
    private fun decide(allow: Boolean) {
        if (busy || (allow && (!consent || !canAuthorize))) return
        val url = source ?: return
        checking = true
        scope.launch {
            try {
                saveDecision(Maintenance(url.toString(), allow, currentDecision?.removed.orEmpty()))
                if (!allow && consent) shown = false
                consent = false
                if (allow) {
                    reload()
                    maintain(false)
                    if (shown && !optional && core.all(::healthy) && outcomes.values.all { it == R.string.addon_done }) {
                        shown = false
                        if (reloadAvailable) remote.refreshIdlePage()
                    }
                }
            } catch (e: Exception) { problem = failure(e); consent = false }
            finally { checking = false }
        }
    }
    fun authorize() = decide(true)
    fun defer() = decide(false)
    fun revoke() = decide(false)
    fun repair() { if (authorized) refresh(true, repair = true) else requestConsent() }
    private suspend fun maintain(repair: Boolean) {
        val url = source ?: return
        if (!authorized || sourceProblem) return
        val plan = core.mapNotNull { it.plan(version, inventory[it.name], url, currentDecision, repair) }
        if (plan.isNotEmpty()) {
            checking = false
            execute(plan)
        }
    }
    fun refresh(manual: Boolean, newAddress: String = address, repair: Boolean = false, page: Int? = null) {
        if (manual) shown = true
        if (busy || consent) return
        if (!manual && !shown) optional = false
        checking = true
        problem = 0
        outcomes.clear()
        scope.launch {
            try {
                requestId?.let { id -> remote.settle(id); pending(null) }
                val url = AddonSource.validate(newAddress, device.root)
                sourceProblem = false
                val fresh = if (url == null) builtIn else try { AddonSource.read(url) } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    sourceProblem = true
                    builtIn
                }
                if (!sourceProblem && newAddress != address) {
                    store.changeDevice(device.root) { it.copy(catalog = newAddress.ifEmpty { null }, maintenance = null) }
                    decision = null
                    address = newAddress
                }
                catalog = fresh
                reload()
                checkedPage = page
                checkedAt = android.os.SystemClock.elapsedRealtime()
                selected = emptySet()
                val prompt = servicePrompt(core, version, currentDecision, dismissedCompatibility == compatibilityKey,
                    checked = !manual && !sourceProblem && url != null)
                if (prompt != ServicePrompt.NONE) {
                    optional = false
                    consent = prompt == ServicePrompt.CONSENT
                    shown = true
                } else if (!optional || !manual) maintain(repair)
            } catch (e: Exception) { problem = failure(e) }
            finally { checking = false }
        }
    }
    fun dismiss() {
        shown = false
        consent = false
        // Acknowledging a version notice must never grant or decline maintenance.
        if (!optional && unmatched && canInstall && dismissedCompatibility != compatibilityKey) {
            val key = compatibilityKey
            dismissedCompatibility = key
            scope.launch {
                try { store.changeDevice(device.root) { it.copy(dismissedCompatibility = key) } }
                catch (_: IOException) { dismissedCompatibility = null }
            }
        }
    }
    fun toggle(p: Addon) {
        if (canInstall && !p.coreComponent && p.available(version, inventory[p.name]))
            selected = if (p.name in selected) selected - p.name else selected + p.name
    }
    fun stop() {
        stopping = true
        val id = requestId ?: return
        scope.launch {
            try { remote.cancel(id) } catch (e: Exception) { problem = failure(e) }
        }
    }
    fun run(items: List<Addon>, action: AddonAction) {
        if (busy || problem != 0 || items.isEmpty() || action == AddonAction.INSTALL && !canInstall) return
        if (action == AddonAction.UPDATE && items.any { !canUpdate(it) }) return
        scope.launch { execute(items.map { ServiceChange(it, action) }) }
    }
    private suspend fun archive(p: Addon, before: BundleState?): JsonElement {
        val spec = AddonSource.verify(requireNotNull(source), p)
        if (!stopping) remote.inspect(spec)
        if (stopping) throw AddonFailure(R.string.addon_cancelled)
        if (remote.inventory(listOf(p.name))[p.name] != before) throw AddonFailure(R.string.addon_changed)
        val id = UUID.randomUUID().toString()
        pending(id)
        if (stopping) { pending(null); throw AddonFailure(R.string.addon_cancelled) }
        return try { remote.install(p, spec, id, before?.enabled ?: true) } catch (e: AddonFailure) {
            if (e.messageId != R.string.addon_timeout) pending(null)
            throw e
        }
    }
    private suspend fun execute(items: List<ServiceChange>) {
        stopping = false
        total = items.size
        try {
            for ((index, change) in items.withIndex()) {
                if (stopping) break
                val (p, action) = change
                val before = inventory[p.name]
                installing = action == AddonAction.INSTALL || action == AddonAction.UPDATE && before?.update != "registry"
                active = p
                step = index + 1
                outcomes.remove(p.name)
                try {
                    if (action == AddonAction.INSTALL && !p.available(version, before)) continue
                    val result = if (installing) archive(p, before) else {
                        if (remote.inventory(listOf(p.name))[p.name] != before) throw AddonFailure(R.string.addon_changed)
                        remote.change(p, action)
                    }
                    reload()
                    if (requestId != null) pending(null)
                    outcomes[p.name] = checkChange(result, action, p.version, inventory[p.name])
                    if (outcomes[p.name] == R.string.addon_done || outcomes[p.name] == R.string.addon_restart) {
                        if (outcomes[p.name] == R.string.addon_done) reloadAvailable = true
                        val d = currentDecision
                        if (d != null && p.coreComponent) {
                            val removed = when (action) {
                                AddonAction.REMOVE, AddonAction.DISABLE -> d.removed + p.name
                                AddonAction.ENABLE, AddonAction.INSTALL -> d.removed - p.name
                                else -> d.removed
                            }
                            if (removed != d.removed) saveDecision(d.copy(removed = removed))
                        }
                    }
                } catch (e: Exception) {
                    val error = failure(e)
                    outcomes[p.name] = error
                    if (requestId != null || error == R.string.addon_timeout || error == R.string.addon_login || error == R.string.addon_changed) {
                        problem = error
                        break
                    }
                }
                if (p.name in inventory) selected -= p.name
            }
        } finally { active = null }
    }
}
