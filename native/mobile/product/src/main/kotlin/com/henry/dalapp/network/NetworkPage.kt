package com.henry.dalapp.network

import android.content.Context
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireNetworkAction as Action
import com.henry.dalapp.contract.resident.WireNetworkLatency
import com.henry.dalapp.contract.resident.WireNetworkPanel
import com.henry.dalapp.contract.resident.WireNetworkPanelNode
import com.henry.dalapp.contract.resident.WireNetworkPanelSource
import com.henry.dalapp.contract.resident.WireNetworkPanelStatus
import com.henry.dalapp.contract.resident.WireNetworkRequest
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.mobile.bindingCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject

internal const val MAX_NETWORK_INPUT_CHARS = 1_048_576

internal val WireNetworkPanelSource.subscription get() = secret != null

internal enum class NodeField(val secret: Boolean = false) {
    SERVER, PORT, USERNAME, PASSWORD(true), UUID(true), TOKEN(true), CIPHER, SNI, SERVER_NAME,
    FLOW, FINGERPRINT, PUBLIC_KEY, SHORT_ID(true), WS_PATH(true), GRPC_SERVICE, OBFS_PASSWORD(true)
}

internal class NetworkPageBinding(private val resident: AndroidResident, private val context: Context) {
    val state = MutableStateFlow<WireNetworkPanel?>(null)
    val readFailed = MutableStateFlow(false)
    private val installed = AndroidProxy.installed(context)

    private suspend fun <T> perform(action: Action, revision: ULong, read: (JsonObject) -> T): T {
        try {
            return read(resident.network(WireNetworkRequest(revision, installed, action)))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            val code = failure.bindingCode()
            if (code == "stale" && action != Action.Read) load()
            val message = when (code) {
                "storage" -> R.string.net_save_error
                "stale" -> when (action) {
                    Action.Test -> R.string.net_test_changed
                    Action.Reset -> R.string.network_restored
                    else -> R.string.network_edit_stale
                }
                "content" -> R.string.network_rules_unavailable
                "missing" -> R.string.net_select_first
                "budget" -> R.string.network_input_too_large
                "unavailable" -> if (action == Action.Test) R.string.net_test_error else R.string.net_subscription_error
                "conflict" -> R.string.network_edit_duplicate
                "invalid" -> when (action) {
                    is Action.Node -> R.string.network_edit_invalid
                    is Action.Source -> R.string.network_edit_url_invalid
                    else -> R.string.net_import_error
                }
                else -> R.string.network_action_failed
            }
            throw IllegalStateException(context.getString(message), failure)
        }
    }
    private suspend fun panel(action: Action, revision: ULong) = perform(action, revision) { result ->
        val page = WireNetworkPanel.read(result)
        state.update { prior ->
            if (prior == null || page.revision > prior.revision || prior.status == WireNetworkPanelStatus.Broken) page
            else prior
        }
        readFailed.value = false
    }

    suspend fun load() {
        val previous = state.value
        readFailed.value = false
        try { panel(Action.Read, 0uL) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: IllegalStateException) {
            if (state.value === previous) readFailed.value = true
        }
    }

    // Dialogs retain the revision displayed when they opened, including while
    // the system picker or a subscription download has the foreground.
    inner class Actions(private val revision: ULong) {
        suspend fun reset() = panel(Action.Reset, revision)
        suspend fun enable(value: Boolean) = panel(Action.Enable(value), revision)
        suspend fun setDomesticDirect(value: Boolean) = panel(Action.Domestic(value), revision)
        suspend fun select(id: String) = panel(Action.Select(id), revision)
        suspend fun test() = perform(Action.Test, revision) { WireNetworkLatency.read(it).elapsed }
        suspend fun refresh(id: String) = panel(Action.Refresh(id), revision)
        suspend fun removeSource(id: String) = panel(Action.Delete(id), revision)
        suspend fun add(name: String, input: String) = panel(Action.Add(name, input), revision)
        suspend fun editNode(node: WireNetworkPanelNode, name: String, fields: Map<NodeField, String>, link: String?) =
            panel(Action.Node(node.id, name, fields.mapKeys { it.key.name }, link), revision)
        suspend fun editSource(source: WireNetworkPanelSource, name: String, url: String?) =
            panel(Action.Source(source.id, name, url), revision)
    }
}
