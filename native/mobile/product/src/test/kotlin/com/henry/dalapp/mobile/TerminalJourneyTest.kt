package com.henry.dalapp.mobile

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

internal class TerminalJourneyTest : OriginalScreenJourney() {
    // A manual connection must only reach the verified account. After losing a write
    // acknowledgement, neither reconnect nor reopen may replay input or grant an assistant access.
    // Violations expose credentials or run commands twice.
    @Test fun manualPtyDoesNotGrantOrReplay() {
        val pin = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
        val secret = "offline-fixture"
        val sent = CopyOnWriteArrayList<String>()
        val closing = AtomicInteger()
        val opened = AtomicInteger()
        val hello = "终端就绪".encodeToByteArray()
        sshChannel = {
            object : AndroidSsh {
                private var pty = false
                private val replies = ArrayDeque<ByteArray>()
                override fun prepare(settings: ByteArray): Boolean {
                    check(secret !in settings.decodeToString())
                    check(settings.json().jsonObject.getValue("account").jsonObject.string("id") == "guest@terminal.invalid:22")
                    return true
                }
                override fun connect(settings: ByteArray, command: ByteArray?): ByteArray {
                    val account = try { settings.json().jsonObject } finally { settings.fill(0) }
                    if (account.string("pin").isEmpty()) {
                        check(command == null && account.flag("verify_only") && account.string("password").isEmpty())
                        return buildJsonObject { put("status", "probe"); put("pin", pin) }.toString().encodeToByteArray()
                    }
                    check(account.string("pin") == pin && account.string("password") == secret)
                    check(command == null)
                    if (account.flag("verify_only")) return """{"status":"ok"}""".encodeToByteArray()
                    pty = true
                    if (pty) {
                        opened.incrementAndGet()
                        replies.add(hello.copyOfRange(0, 2))
                        replies.add(hello.copyOfRange(2, hello.size))
                    }
                    return """{"status":"connected"}""".encodeToByteArray()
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
            runBlocking {
                AssistantModels(resident, UiMessages()).create("小棠")
                val probe = resident.deviceMcp("probe") {
                    put("host", "terminal.invalid"); put("port", "22"); put("user", "guest")
                }
                assertEquals(pin, probe.getValue("account").jsonObject.string("pin"))
                val saved = resident.deviceMcp("login") {
                    put("nonce", probe.number("nonce")); put("password", secret); put("key", "")
                }
                assertEquals("ok", saved.string("status"))
                val verified = resident.deviceMcp("test_account") {
                    put("account", saved.string("account")); put("pin", pin)
                }
                assertEquals("ok", verified.string("status"))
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
            val accounts = h.tools("device_mcp") { put("op", "list") }.jsonObject
            assertFalse(accounts.toString().contains(secret))
            val row = accounts.getValue("accounts").jsonArray.single().jsonObject
            assertTrue(row.getValue("shell").jsonObject.getValue("grant").jsonArray.isEmpty())
            assertEquals(listOf("pwd\n", "\t"), sent.toList())
            assertEquals(2, opened.get())
            assertTrue(calls.isEmpty())
        }
    }
}
