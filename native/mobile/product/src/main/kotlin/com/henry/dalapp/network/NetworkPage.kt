package com.henry.dalapp.network

import android.content.Context
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal const val MAX_NETWORK_INPUT_CHARS = 1_048_576

@Serializable
internal class NetworkNode(
    val id: String, val name: String, val sourceId: String, val config: Map<String, String>,
    val selected: Boolean, val active: Boolean,
)

@Serializable
internal class NetworkSource(val id: String, val name: String, val url: String?) {
    val subscription get() = url != null
}
@Serializable
internal class NetworkPage(
    val revision: Long, val enabled: Boolean, val status: String,
    val selected: String?, val nodes: List<NetworkNode>,
    val sources: List<NetworkSource>, val skippedNodes: Int,
    val rulesUnavailable: Boolean, val canToggle: Boolean, val canTest: Boolean,
    val split: Boolean, val canSplit: Boolean, val testUrl: String,
)

internal enum class NodeField(val secret: Boolean = false) {
    SERVER, PORT, USERNAME, PASSWORD(true), UUID(true), TOKEN(true), CIPHER, SNI, SERVER_NAME,
    FLOW, FINGERPRINT, PUBLIC_KEY, SHORT_ID(true), WS_PATH(true), GRPC_SERVICE, OBFS_PASSWORD(true)
}

internal class NetworkPageBinding(private val resident: AndroidResident, private val context: Context) {
    val state = MutableStateFlow<NetworkPage?>(null)
    val readFailed = MutableStateFlow(false)
    private val installed = AndroidProxy.installed(context)
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun perform(action: String, revision: Long, fields: JsonObjectBuilder.() -> Unit = {}): JsonObject {
        try {
            val result = resident.network(buildJsonObject {
                put("action", action)
                put("revision", revision)
                put("coreInstalled", installed)
                fields()
            })
            if (action != "test") {
                val page = json.decodeFromJsonElement<NetworkPage>(result)
                state.update { prior -> if (prior == null || page.revision > prior.revision || prior.status == "broken") page else prior }
                readFailed.value = false
            }
            return result
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            val code = failure.bindingCode()
            if (code == "stale" && action != "read") load()
            val message = when (code) {
                "storage" -> R.string.net_save_error
                "stale" -> when (action) {
                    "test" -> R.string.net_test_changed
                    "reset" -> R.string.network_restored
                    else -> R.string.network_edit_stale
                }
                "content" -> R.string.network_rules_unavailable
                "missing" -> R.string.net_select_first
                "budget" -> R.string.network_input_too_large
                "unavailable" -> if (action == "test") R.string.net_test_error else R.string.net_subscription_error
                "conflict" -> R.string.network_edit_duplicate
                "invalid" -> when (action) {
                    "node" -> R.string.network_edit_invalid
                    "source" -> R.string.network_edit_url_invalid
                    else -> R.string.net_import_error
                }
                else -> R.string.network_action_failed
            }
            throw IllegalStateException(context.getString(message), failure)
        }
    }
    suspend fun load() {
        val previous = state.value
        readFailed.value = false
        try { perform("read", 0) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: IllegalStateException) {
            if (state.value === previous) readFailed.value = true
        }
    }

    // Dialogs retain the revision displayed when they opened, including while
    // the system picker or a subscription download has the foreground.
    inner class Actions(private val revision: Long) {
        suspend fun reset() { perform("reset", revision) }
        suspend fun enable(value: Boolean) { perform("enable", revision) { put("value", value) } }
        suspend fun setDomesticDirect(value: Boolean) { perform("domestic", revision) { put("value", value) } }
        suspend fun select(id: String) { perform("select", revision) { put("id", id) } }
        suspend fun test() = perform("test", revision).getValue("elapsed").jsonPrimitive.long
        suspend fun refresh(id: String) { perform("refresh", revision) { put("id", id) } }
        suspend fun removeSource(id: String) { perform("delete", revision) { put("id", id) } }
        suspend fun add(name: String, input: String) {
            perform("add", revision) { put("name", name); put("input", input) }
        }
        suspend fun editNode(node: NetworkNode, name: String, fields: Map<NodeField, String>, link: String?) {
            perform("node", revision) {
                put("id", node.id)
                put("name", name)
                if (link != null) put("link", link)
                putJsonObject("fields") { fields.forEach { (key, value) -> put(key.name, value) } }
            }
        }
        suspend fun editSource(source: NetworkSource, name: String, url: String?) {
            perform("source", revision) {
                put("id", source.id)
                put("name", name)
                if (url != null) put("url", url)
            }
        }
    }
}
