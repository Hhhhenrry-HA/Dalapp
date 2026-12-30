package com.henry.dalapp.mobile

import androidx.compose.ui.semantics.*
import com.henry.dalapp.R
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.UUID

internal class BackupJourneyTest : OriginalScreenJourney() {
    // A failed owner-key write cannot publish a half-restored copy. Reopening
    // and deleting one copy must preserve the original and its sibling (data loss).
    @Test fun copiesDoNotReplaceTheLiveInbox() {
        fun id() = UUID.randomUUID().toString().replace("-", "")
        val first = id()
        val second = id()
        val password = "archive-journey"
        val live = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val who = runBlocking { models.create("归档好友") }
            screen(resident) {
                button(getString(R.string.home_me))
                button(getString(R.string.assistant_drawer_settings))
                await {
                    has(getString(R.string.archive_title)) || (has(getString(R.string.settings_models)) &&
                        nodes().firstNotNullOfOrNull {
                            it.config.getOrNull(SemanticsActions.ScrollBy)?.action
                        }?.invoke(0f, 2000f) == true)
                }
                button(getString(R.string.archive_title))
                await { has(getString(R.string.archive_export)) }
            }
            val receipt = h.archive("export", first) {
                put("password", password)
                putJsonObject("selection") {
                    putJsonArray("assistants") { add(who) }
                    put("include_channels", true)
                    put("include_resources", true)
                }
            }.jsonObject
            runBlocking { models.create("仅原机") }
            receipt.string("source_home") to h.transfer(first)
        }
        val encrypted = live.second.readBytes()
        val session = ResidentSession()
        // Simulate the platform vault only; the importer, key slot, verification,
        // directory publish, archive reader and restart are the product JNI path.
        val vault = object : ServiceConnections.Editable {
            override fun load(slot: ByteArray) = data[slot.decodeToString()]?.copyOf()
            override fun save(slot: ByteArray, value: ByteArray) {
                if (failWrite) throw IOException()
                data[slot.decodeToString()] = value.copyOf()
            }
            override fun forgetBoth(service: String) = error("Unexpected service edit")
        }
        fun request(op: String, copy: String) = session.toolSettings(buildJsonObject {
            put("home", live.first)
            put("action", "backup")
            put("op", op)
            put("id", copy)
            if (op == "restore") put("password", password)
        }.toString().encodeToByteArray(), vault).json()
        fun reopen(block: () -> Unit) {
            session.startWith(live.second.parentFile, owner.copyOf(), false, vault, vault, http)
            try { block() } finally { session.close() }
        }
        reopen {
            assertFalse(live.second.exists())
            live.second.writeBytes(encrypted)
            failWrite = true
            assertTrue(runCatching { request("restore", first) }.exceptionOrNull() is NativeBinding.Failure)
            assertTrue(request("list", first).jsonObject.getValue("copies").jsonArray.isEmpty())
            failWrite = false
            request("restore", first)
            live.second.resolveSibling("transfer-$second").writeBytes(encrypted)
            request("restore", second)
        }
        reopen {
            request("delete", first)
            assertTrue(runCatching { request("inbox", first) }.exceptionOrNull() is NativeBinding.Failure)
            val inbox = request("inbox", second).jsonObject.getValue("rows").jsonArray
            assertEquals("归档好友", inbox.single().jsonObject.string("name"))
        }
        home(false).use { h ->
            assertEquals(2, h.command("inbox").jsonArray.size)
            assertEquals(second, h.archive("list").jsonObject.getValue("copies").jsonArray.single().jsonObject.string("id"))
        }
    }
}
