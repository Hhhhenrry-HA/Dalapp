package com.henry.dalapp.ui.screens

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal val LocalFriendMail = staticCompositionLocalOf<FriendMail> { error("No phone inbox") }

/** Activity binding only. Lists, receipts and the next due delivery come from Rust. */
internal class FriendMail(
    private val resident: AndroidResident, private val devices: DeviceList, private val scope: CoroutineScope,
) {
    var rows by mutableStateOf(emptyList<InboxRow>())
        private set
    var failed by mutableStateOf(false)
        private set
    private var missing = emptyList<JsonObject>()
    private var generation by mutableIntStateOf(0)
    val refresh get() = generation

    fun client(row: InboxRow, pageScope: CoroutineScope) = Vps(devices, checkNotNull(row.host), pageScope)

    suspend fun reload() {
        val data = resident.deviceMcp("friends") { put("method", "list") }
        rows = Json.decodeFromJsonElement(data.getValue("rows"))
        missing = data.rows("missing")
        failed = data.on("failed")
    }

    suspend fun edit(address: String, method: String, fields: JsonObjectBuilder.() -> Unit = {}): JsonObject {
        val result = resident.deviceMcp("friends") {
            put("method", method); put("address", address); fields()
        }
        if (method != "open") generation++
        return result
    }

    suspend fun resume() {
        val paused = mutableSetOf<String>()
        while (currentCoroutineContext().isActive) {
            try {
                reload()
                // Only bootstrap confirmed 42 pairings without a roster, or
                // finish an explicit contact edit. Never enumerate SSH logins.
                for (host in missing) {
                    val home = host.string("server")
                    if (home in paused) continue
                    val ui = Vps(devices, host, scope, interactive = false)
                    val retryable = background {
                        ui.checkPairedHost(host)
                        ui.peer("friends")
                    }
                    if (!retryable) paused.add(home)
                    reload()
                }
                val waiting = rows.filter { (it.pending || it.initial) && it.key !in paused }
                if (paused.isNotEmpty()) failed = true
                if (waiting.isEmpty() && missing.all { it.string("server") in paused }) return
                for (row in waiting.sortedByDescending { it.pending }) {
                    val host = checkNotNull(row.host)
                    val ui = Vps(devices, host, scope, interactive = false)
                    val retryable = background {
                        ui.checkPairedHost(host)
                        ui.conversation(row, viewed = false)
                    }
                    if (!retryable) paused.add(row.key)
                    reload()
                }
                if (paused.isNotEmpty()) failed = true
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { failed = true; return }
            delay(6000)
        }
    }

    private suspend fun background(action: suspend () -> Unit): Boolean {
        try { action(); return true }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) {
            // No connectivity indicators on the home tabs. Retry transient
            // failures; a permanent local failure needs an explicit retry.
            return failure.bindingCode() in setOf("connection", "busy", "BUSY", "stale", "CHANGED", "INACTIVE", "UNCONFIRMED")
        }
    }
}

internal suspend fun Vps.conversation(row: InboxRow, viewed: Boolean) = peer("conversation") {
    put("target", checkNotNull(row.target))
    put("viewed", viewed)
}.jsonObject

@Composable
internal fun rememberFriendMail(resident: AndroidResident, root: Boolean, retry: Int): FriendMail {
    val devices = rememberDevices(resident, load = false)
    val scope = rememberCoroutineScope()
    val mail = remember(resident, devices) { FriendMail(resident, devices, scope) }
    val owner = LocalLifecycleOwner.current
    if (root) LaunchedEffect(mail, owner, retry, mail.refresh) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { mail.resume() }
    }
    return mail
}
