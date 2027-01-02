package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.WireDeviceCommand
import com.henry.dalapp.contract.resident.WireDeviceOverview
import com.henry.dalapp.contract.resident.WireSshLogin
import com.henry.dalapp.contract.resident.WireSshOutcome
import com.henry.dalapp.contract.resident.WireSshSetup

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import com.henry.dalapp.R
import com.henry.dalapp.session.UiMessages
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class TerminalJourneyTest : LibraryJourney() {
    // A manual connection must only reach the verified account. After losing a write
    // acknowledgement, neither reconnect nor reopen may replay input or grant an assistant access.
    // Violations expose credentials or run commands twice.
    @Test fun manualPtyDoesNotGrantOrReplay() {
        val pin = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
        val secret = "offline-fixture"
        val oldSecret = "initial-fixture"
        val first = "initial.invalid"
        val before = "owner@initial.invalid:23"
        val after = "guest@terminal.invalid:22 · /srv/work"
        val logins = AtomicInteger()
        val sent = CopyOnWriteArrayList<String>()
        val closing = AtomicInteger()
        val opened = AtomicInteger()
        val hello = "终端就绪".encodeToByteArray()
        sshChannel = {
            object : AndroidSsh {
                private var pty = false
                private var host = ""
                private val replies = ArrayDeque<ByteArray>()
                fun reply(outcome: WireSshOutcome) = outcome.wire().toString().encodeToByteArray()
                override fun prepare(settings: ByteArray): Boolean {
                    check(secret !in settings.decodeToString() && oldSecret !in settings.decodeToString())
                    host = WireSshSetup.read(settings.json()).host
                    check(host in setOf(first, "terminal.invalid"))
                    return true
                }
                override fun connect(settings: ByteArray, command: ByteArray?): ByteArray {
                    val login = try { WireSshLogin.read(settings.json()) } finally { settings.fill(0) }
                    if (login.pin.isEmpty()) {
                        check(command == null && login.verify_only && login.password.isEmpty())
                        return reply(WireSshOutcome.Probe(pin))
                    }
                    check(login.pin == pin)
                    check(login.password == if (host == first) oldSecret else secret)
                    check(command == null)
                    if (login.verify_only) {
                        logins.incrementAndGet()
                        return reply(WireSshOutcome.Ok)
                    }
                    check(host != first && "/srv/work" in login.shell_start.orEmpty())
                    pty = true
                    if (pty) {
                        opened.incrementAndGet()
                        replies.add(hello.copyOfRange(0, 2))
                        replies.add(hello.copyOfRange(2, hello.size))
                    }
                    return reply(WireSshOutcome.Connected("ssh-ed25519 fixture"))
                }
                override fun write(frame: ByteArray) {
                    check(pty)
                    sent.add(frame.decodeToString())
                    if (sent.size == 1) throw IOException()
                }
                override fun poll() = replies.removeFirstOrNull() ?: byteArrayOf()
                override fun close() { if (pty) closing.incrementAndGet() }
            }
        }
        home(true).use { h ->
            val resident = AndroidResident { h }
            runBlocking { AssistantModels(resident, UiMessages()).create("小棠") }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_devices))
                button(getString(R.string.ext_ssh_accounts))
                button(getString(R.string.ext_ssh_new))
                fill(1, "initial.invalid")
                fill(2, "23")
                fill(3, "owner")
                fill(5, oldSecret)
                button(getString(R.string.ext_ssh_check_host))
                await { has(before) && has(pin) }
                button(getString(R.string.ext_ssh_connect_save))
                button(getString(R.string.host_edit_connection))
                fill(1, "terminal.invalid")
                fill(2, "22")
                fill(3, "guest")
                fill(4, "/srv/work")
                // Opt out of using the original login before entering a different one.
                click { it.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On }
                fill(5, secret)
                button(getString(R.string.ext_ssh_check_host))
                await { has(after) && has(pin) }
                button(getString(R.string.ext_ssh_connect_save))
                await { has(after) && !has(before) && logins.get() == 2 }
                button(getString(R.string.devices_ssh_test))
                await { logins.get() == 3 }
                assertEquals(0, opened.get())
                assertTrue(sent.isEmpty())
            }
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_devices))
                button(getString(R.string.ext_ssh_accounts))
                await { has(after) }
                button(getString(R.string.devices_terminal))
                await { has(hello.decodeToString()) }
                type("pwd")
                icon(getString(R.string.terminal_send))
                await { has(getString(R.string.terminal_unsure)) && closing.get() == 1 }
                icon(getString(R.string.terminal_reconnect))
                await { opened.get() == 2 && has(getString(R.string.terminal_connected)) }
                button(getString(R.string.terminal_tab))
                await { sent.size >= 2 }
                onBackPressedDispatcher.onBackPressed()
                button(getString(R.string.terminal_leave))
                await { closing.get() == 2 }
            }
        }
        home(false).use { h ->
            val accounts = h.device(WireDeviceCommand.Overview)
            assertFalse(accounts.toString().contains(secret))
            assertFalse(accounts.toString().contains(oldSecret))
            val row = WireDeviceOverview.read(accounts).accounts.single()
            assertEquals(after, row.id)
            assertEquals("/srv/work", row.root)
            assertEquals(pin, row.pin)
            assertTrue(row.shell.grant.isEmpty())
            assertEquals(listOf("pwd\n", "\t"), sent.toList())
            assertEquals(2, opened.get())
            assertTrue(calls.isEmpty())
        }
    }
}
