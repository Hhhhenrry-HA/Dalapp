package com.henry.dalapp.ui.screens

import com.henry.dalapp.contract.resident.WireAccountRow
import com.henry.dalapp.contract.resident.WireDeviceCommand
import com.henry.dalapp.contract.resident.WireTerminalAction
import com.henry.dalapp.contract.resident.WireTerminalEnd
import com.henry.dalapp.contract.resident.WireTerminalOpenReply
import com.henry.dalapp.contract.resident.WireTerminalReply

import androidx.compose.runtime.*
import com.henry.dalapp.R
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Where a terminal opens: a saved SSH login, or one assistant's phone workspace. */
internal sealed interface TerminalTarget {
    val title: String
    data class Remote(val account: WireAccountRow) : TerminalTarget { override val title get() = account.id }
    data class Local(override val title: String, val assistant: String) : TerminalTarget
}

/** One screen's transient input and display. The connection belongs to Rust. */
internal class TerminalSession(private val devices: DeviceList, private val target: TerminalTarget,
    private val copied: (String) -> Unit) {
    val local = target is TerminalTarget.Local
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
            val destination = when (target) {
                is TerminalTarget.Local -> WireDeviceCommand.LocalTerminal(id, target.assistant)
                is TerminalTarget.Remote -> WireDeviceCommand.TerminalOpen(id, target.account.id, target.account.pin)
            }
            val reply = devices.openTerminal(destination) ?: return
            if (reply !is WireTerminalOpenReply.Connected) {
                issue = openIssue(reply)
                return
            }
            status = Status.Connected
            recovered = reply.recovered
            clear()
            val display = TerminalText()
            while (currentCoroutineContext().isActive) {
                pending?.let { input ->
                    writing = true
                    val sent = devices.terminal(id, WireTerminalAction.Write(input.bytes))
                    writing = false
                    if (sent != WireTerminalReply.Written) {
                        issue = exchangeIssue(sent)
                        return
                    }
                    if (input.revision == revision) edit("")
                    pending = null
                }
                when (val packet = devices.terminal(id, WireTerminalAction.Read)) {
                    is WireTerminalReply.Output -> {
                        if (packet.text.isNotEmpty()) output = display.append(output, packet.text)
                        delay(if (packet.text.isEmpty()) 80L else 16L)
                    }
                    is WireTerminalReply.End -> {
                        if (packet.text.isNotEmpty()) output = display.append(output, packet.text)
                        issue = when (packet.reason) {
                            WireTerminalEnd.Local -> 0
                            WireTerminalEnd.CheckRoot -> R.string.terminal_check_root
                            WireTerminalEnd.Lost -> R.string.terminal_lost
                        }
                        return
                    }
                    else -> {
                        issue = exchangeIssue(packet)
                        return
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            issue = when {
                writing -> R.string.terminal_unsure
                local -> R.string.terminal_local_failed
                status == Status.Connecting -> R.string.ext_ssh_connection
                else -> R.string.terminal_lost
            }
        } finally {
            status = Status.Closing
            pending = null
            try {
                when (val result = withContext(NonCancellable) { devices.terminal(id, WireTerminalAction.Close) }) {
                    WireTerminalReply.Closed -> Unit
                    is WireTerminalReply.Copy -> copied(result.folder)
                    else -> {
                        closeFailed = true
                        issue = when (result) {
                            WireTerminalReply.LocalEntry -> R.string.terminal_local_entry
                            WireTerminalReply.LocalLarge -> R.string.terminal_local_large
                            WireTerminalReply.LocalBusy -> R.string.terminal_local_save_busy
                            WireTerminalReply.LocalPending -> R.string.terminal_local_pending
                            else -> R.string.terminal_close_unconfirmed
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

    private fun openIssue(reply: WireTerminalOpenReply) = when (reply) {
        WireTerminalOpenReply.Busy -> R.string.terminal_busy
        WireTerminalOpenReply.Stale -> R.string.terminal_stale
        WireTerminalOpenReply.NoShell -> R.string.terminal_denied
        WireTerminalOpenReply.Login -> R.string.ext_ssh_login
        WireTerminalOpenReply.Key -> R.string.ext_ssh_key
        WireTerminalOpenReply.Changed -> R.string.ext_ssh_changed
        WireTerminalOpenReply.Unavailable -> R.string.ext_ssh_offline
        WireTerminalOpenReply.LocalBusy -> R.string.terminal_local_busy
        WireTerminalOpenReply.LocalFailed -> R.string.terminal_local_failed
        else -> R.string.ext_ssh_connection
    }

    private fun exchangeIssue(reply: WireTerminalReply) = when (reply) {
        WireTerminalReply.Route -> R.string.terminal_route
        WireTerminalReply.Stale -> R.string.terminal_stale
        WireTerminalReply.Unconfirmed -> R.string.terminal_unsure
        WireTerminalReply.LocalFailed -> R.string.terminal_local_failed
        else -> R.string.terminal_lost
    }
}
