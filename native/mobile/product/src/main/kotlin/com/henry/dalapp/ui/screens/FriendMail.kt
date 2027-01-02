package com.henry.dalapp.ui.screens

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.contract.resident.WireMailChange
import com.henry.dalapp.contract.resident.WireDeviceCommand
import com.henry.dalapp.contract.resident.WireMailOperation
import com.henry.dalapp.contract.resident.WireMailRoute
import com.henry.dalapp.contract.resident.WireMailView
import com.henry.dalapp.contract.resident.WirePeerOperation
import com.henry.dalapp.contract.resident.WireMailDirectory
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.*

internal val LocalFriendMail = staticCompositionLocalOf<FriendMail> { error("No phone inbox") }

/** Activity binding only. Lists, receipts and the next due delivery come from Rust. */
internal class FriendMail(
    private val resident: AndroidResident, private val devices: DeviceList, private val scope: CoroutineScope,
) {
    var rows by mutableStateOf(emptyList<InboxRow>())
        private set
    var failed by mutableStateOf(false)
        private set
    private var generation by mutableIntStateOf(0)
    val refresh get() = generation

    fun client(row: InboxRow, pageScope: CoroutineScope) = Vps(devices, checkNotNull(row.host).route(), pageScope)

    private suspend fun request(input: WireMailOperation) =
        resident.device(WireDeviceCommand.Friends(input))

    suspend fun reload(failures: Map<String, String> = emptyMap()): List<WireMailRoute> {
        val data = WireMailDirectory.read(request(WireMailOperation.List(failures)))
        rows = data.rows.map { InboxRow.remote(it) }
        failed = data.failed
        return data.routes
    }

    suspend fun open(address: String) = WireMailView.read(request(WireMailOperation.Open(address)))

    suspend fun edit(address: String, change: WireMailChange): WireMailView {
        val result = WireMailView.read(request(WireMailOperation.Edit(address, change)))
        generation++
        return result
    }

    suspend fun resume() {
        val failures = mutableMapOf<String, String>()
        try {
            var routes = reload()
            while (routes.isNotEmpty() && currentCoroutineContext().isActive) {
                for (route in routes) {
                    val ui = Vps(devices, route.host.route(), scope, interactive = false)
                    try {
                        ui.inspectHost()
                        ui.peer(route.target?.let { WirePeerOperation.Conversation(it, viewed = false) }
                            ?: WirePeerOperation.Friends)
                        failures.remove(route.key)
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) { failures[route.key] = failure.bindingCode().orEmpty() }
                    routes = reload(failures)
                }
                if (routes.isNotEmpty()) delay(6000)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { failed = true }
    }
}

internal suspend fun Vps.conversation(row: InboxRow, viewed: Boolean) =
    WireMailView.read(peer(WirePeerOperation.Conversation(checkNotNull(row.target), viewed)))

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
