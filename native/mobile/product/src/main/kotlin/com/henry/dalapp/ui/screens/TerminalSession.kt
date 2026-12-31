package com.henry.dalapp.ui.screens

import androidx.compose.runtime.*
import com.henry.dalapp.R
import com.henry.dalapp.mobile.bindingCode
import com.henry.dalapp.mobile.string
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

/** One screen's transient input and display. The connection belongs to Rust. */
internal class TerminalSession(private val devices: DeviceList, private val account: JsonObject,
    private val copied: (String) -> Unit) {
    val local = "assistant" in account
    var recovered by mutableStateOf(false)
        private set
    enum class Status(val label: Int) {
        Connecting(R.string.terminal_connecting), Connected(R.string.terminal_connected),
        Closing(R.string.terminal_closing), Closed(R.string.terminal_closed)
    }
    private enum class Action { Reconnect, Leave }
    private val actions = Channel<Action>(Channel.CONFLATED)
    private var closeFailed = false
    private data class Input(val bytes: String, val revision: Long?)
    private var pending by mutableStateOf<Input?>(null)
    private var revision = 0L
    var draft by mutableStateOf("")
        private set
    var status by mutableStateOf(Status.Connecting)
        private set
    var issue by mutableIntStateOf(0)
        private set
    var output by mutableStateOf("")
        private set
    val active get() = status != Status.Closed
    val ready get() = status == Status.Connected && pending == null

    fun edit(text: String) {
        revision++
        draft = text
    }

    fun submit() {
        if (ready && draft.isNotBlank()) pending = Input(draft + "\n", revision)
    }

    fun shortcut(bytes: String) {
        if (ready) pending = Input(bytes, null)
    }

    fun clear() { output = "" }
    fun reconnect() = finish(Action.Reconnect)
    fun leave() = finish(Action.Leave)

    private fun finish(action: Action) {
        if (status == Status.Closing || (action == Action.Reconnect && active && !ready)) return
        status = Status.Closing
        actions.trySend(action)
    }

    suspend fun run(leave: () -> Unit) = coroutineScope {
        var connection = launch { visit() }
        for (action in actions) {
            // A new visit never inherits a pending input or an unconfirmed disconnect.
            closeFailed = false
            connection.cancelAndJoin()
            status = Status.Closed
            if (closeFailed) continue
            if (action == Action.Leave) {
                leave()
                break
            }
            connection = launch { visit() }
        }
    }

    private suspend fun visit() {
        val id = UUID.randomUUID().toString()
        status = Status.Connecting
        issue = 0
        var writing = false
        try {
            val reply = devices.connect("terminal_open", buildJsonObject {
                if (local) put("assistant", account.string("assistant"))
                else {
                    put("account", account.string("id"))
                    put("pin", account.string("pin"))
                }
                put("visit", id)
            }) ?: return
            if (reply.string("status") != "connected") {
                issue = connectionIssue(reply.string("status"))
                return
            }
            status = Status.Connected
            recovered = reply["recovered"] == JsonPrimitive(true)
            clear()
            val display = TerminalText()
            while (currentCoroutineContext().isActive) {
                pending?.let { input ->
                    writing = true
                    val sent = devices.terminal(id, "write", input.bytes)
                    writing = false
                    if (sent.string("status") != "ok") {
                        issue = connectionIssue(sent.string("status"))
                        return
                    }
                    if (input.revision == revision) edit("")
                    pending = null
                }
                val packet = devices.terminal(id, "read")
                val result = packet.string("status")
                if (result != "ok" && result != "end") {
                    issue = connectionIssue(result)
                    return
                }
                val text = packet.string("text")
                if (text.isNotEmpty()) output = display.append(output, text)
                if (result == "end") {
                    issue = when {
                        local -> 0
                        account["root"]?.jsonPrimitive?.content?.isNotBlank() == true -> R.string.terminal_check_root
                        else -> R.string.terminal_lost
                    }
                    return
                }
                delay(if (text.isEmpty()) 80L else 16L)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            issue = when {
                writing && failure.bindingCode() != "stale" -> R.string.terminal_unsure
                local && failure.bindingCode() == "busy" -> R.string.terminal_local_busy
                local -> R.string.terminal_local_failed
                status == Status.Connecting -> connectionIssue(failure.bindingCode())
                failure.bindingCode() == "stale" -> R.string.terminal_stale
                else -> R.string.terminal_lost
            }
        } finally {
            status = Status.Closing
            pending = null
            try {
                val result = withContext(NonCancellable) { devices.terminal(id, "close") }
                if (local) when (result.string("status")) {
                    "closed" -> Unit
                    "copy" -> copied(result.string("folder"))
                    else -> {
                        closeFailed = true
                        issue = when (result.string("status")) {
                            "local_entry" -> R.string.terminal_local_entry
                            "local_large" -> R.string.terminal_local_large
                            "local_busy" -> R.string.terminal_local_save_busy
                            else -> R.string.terminal_local_pending
                        }
                    }
                }
            }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                closeFailed = true
                issue = if (local) R.string.terminal_local_pending else R.string.terminal_close_unconfirmed
            }
            finally { status = Status.Closed }
        }
    }

    private fun connectionIssue(code: String?) = when (code) {
        "busy" -> R.string.terminal_busy
        "stale" -> R.string.terminal_stale
        "no_shell" -> R.string.terminal_denied
        "route" -> R.string.terminal_route
        "login", "key", "changed", "unavailable" -> deviceMessage(code)
        else -> R.string.ext_ssh_connection
    }
}
