package com.henry.dalapp.mobile

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.integration.ChatNotifications
import com.henry.dalapp.integration.chatLocation
import com.henry.dalapp.session.UiMessages
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class NotificationJourneyTest : OriginalScreenJourney() {
    // A reply queued before locking or losing permission cannot incur a charge.
    // Its text belongs only to the original chat. Recovering it once must not
    // overwrite an editor draft or cause a delayed delivery to send again.
    @Test fun lockWhileWaitingThenRecoverInTheOriginalEditor() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
        val guard = shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java)))
        shadowOf(checkNotNull(app.getSystemService(PowerManager::class.java))).setIsInteractive(true)
        guard.setIsDeviceLocked(false)
        guard.setKeyguardLocked(false)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val name = "核对员"
        val id = home(true).use { h ->
            val resident = AndroidResident { h }
            val cards = ChatNotifications(app, resident)
            val models = AssistantModels(resident, UiMessages())
            val who = runBlocking {
                val contact = models.create(name)
                models.saveProfile(ProviderProfile(name = "服务", baseUrl = "https://model.invalid",
                    apiKey = "sample", models = listOf(ProviderModel(modelId = "main", supportsReasoning = false))))
                models.choose(resident.chat.page(contact).stamp, models.directory(contact).first.single().toPresets().single())
                contact
            }
            val controls = h.command("phone_controls").jsonObject
            h.command("phone_controls") {
                putJsonArray("edit") {
                    add(controls)
                    add(JsonObject(controls + mapOf("alerts" to JsonPrimitive(true), "inline_reply" to JsonPrimitive(true))))
                }
            }
            h.command("draft") {
                put("address", who)
                putJsonObject("edit") { put("text", "原稿"); putJsonArray("files") {} }
            }
            val tag = chatLocation(who).toString()
            fun posted() = manager.activeNotifications.single { it.tag == tag }
            fun pending() = h.command("reply_draft") { put("address", who) }
            fun draft() = h.command("draft") { put("address", who) }.jsonObject.string("text")
            suspend fun nextCard(): JsonObject {
                fun read() = h.command("phone_signals") { put("foreground", false) }.jsonObject
                var state = read()
                withTimeout(15_000) {
                    while (state.getValue("cards").jsonArray.isEmpty()) {
                        delay(10)
                        state = read()
                    }
                }
                return state
            }
            fun post(request: String, input: String) = runBlocking {
                resident.submitQuestion(who, request, false, request)
                cards.sync(nextCard(), false)
                val action = posted().notification.actions.single()
                val intent = Intent(shadowOf(action.actionIntent).savedIntent)
                RemoteInput.addResultsToIntent(action.remoteInputs, intent, Bundle().apply {
                    putCharSequence(action.remoteInputs.single().resultKey, input)
                })
                intent
            }
            val first = post("first", "未发文字")
            runBlocking {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val blocker = async(Dispatchers.IO) {
                    resident.read { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
                }
                try {
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    val delivery = async(start = CoroutineStart.UNDISPATCHED) {
                        cards.receiveReply(first, SystemClock.elapsedRealtime())
                    }
                    guard.setKeyguardLocked(true)
                    release.countDown()
                    delivery.await()
                } finally {
                    release.countDown()
                    guard.setKeyguardLocked(false)
                    blocker.await()
                }
            }
            assertEquals("未发文字", pending().jsonObject.string("body"))
            assertEquals("原稿", draft())
            assertTrue(posted().notification.actions.isNullOrEmpty())
            assertEquals(tag, shadowOf(posted().notification.contentIntent).savedIntent.data.toString())
            screen(resident) {
                button(name)
                button(getString(R.string.reply_pending_accept))
                await { draft() == "原稿\n未发文字" }
            }
            val second = post("second", "保留原件")
            runBlocking { cards.receiveReply(first, SystemClock.elapsedRealtime()) }
            assertTrue(pending() is JsonNull)
            assertEquals(second.data, shadowOf(posted().notification.actions.single().actionIntent).savedIntent.data)
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            try { runBlocking { cards.receiveReply(second, SystemClock.elapsedRealtime()) } }
            finally { shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS) }
            assertEquals("保留原件", pending().jsonObject.string("body"))
            // A newer, valid reply can send once without consuming either
            // the editor or the previous card's unclaimed input.
            val third = post("third", "发送本次")
            runBlocking {
                repeat(2) { cards.receiveReply(third, SystemClock.elapsedRealtime()) }
                nextCard()
            }
            assertEquals("保留原件", pending().jsonObject.string("body"))
            who
        }
        home(false).use { h ->
            assertEquals("原稿\n未发文字", h.command("draft") { put("address", id) }.jsonObject.string("text"))
            assertTrue(h.command("reply_draft") { put("address", id) } is JsonNull)
            val page = runBlocking { AndroidResident { h }.chat.page(id) }
            assertEquals(1, page.turns.count { turn -> turn.lines.any { it.content == "发送本次" } })
            assertEquals(4, calls.size)
        }
    }
}
