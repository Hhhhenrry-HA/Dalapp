package com.henry.dalapp.ui.screens

import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.mobile.PhoneHome
import com.henry.dalapp.mobile.avatar
import com.henry.dalapp.mobile.appearance
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class InboxRow(
    val address: String, val name: String, val room: Long?, val members: Int, val run: Long?,
    val phase: String?, val active: Boolean, val attention: Boolean, val automatic: Boolean, val muted: Boolean, val pinned: Boolean,
    val hidden: Boolean, val unread: Boolean, val stamp: Long, val at: Long, val excerpt: String, val draft: String?,
    val history_epoch: Long = 0,
    val host: JsonObject? = null, val target: JsonObject? = null,
    val initial: Boolean = false, val pending: Boolean = false,
) {
    val key get() = address
    val group get() = room != null
}

internal class Inbox(val rows: List<InboxRow>, val actions: InboxActions, val loading: Boolean,
    val failed: Boolean, val retry: () -> Unit, remote: List<InboxRow>) {
    // Only phone contacts can receive a local shell, backup or skill grant.
    val friends = rows.filterNot { it.group }
    val directory = friends + remote
    val groups = rows.filter { it.group }
    val messages = (rows + remote).filterNot { it.hidden }.sortedWith(
        compareByDescending<InboxRow> { it.pinned }.thenByDescending { it.at })
    val unread = messages.count { it.unread && !it.muted }
}

internal class InboxActions(private val resident: AndroidResident, private val submit: (suspend () -> Unit) -> Unit,
    private val mail: FriendMail) {
    suspend fun linkedMembers(): Map<Long, Int> {
        val reply = resident.deviceMcp("vps") {
            put("method", "collaborate")
            putJsonObject("data") { put("op", "room_counts") }
        }
        return Json.decodeFromJsonElement(reply.getValue("value"))
    }

    suspend fun avatar(context: android.content.Context, key: String, uri: android.net.Uri?) {
        resident.avatar(context, key, uri, resident.appearance().avatarEdge)
    }

    private fun change(key: String, kind: String, fields: JsonObjectBuilder.() -> Unit) = submit {
        if (mail.rows.any { it.key == key }) {
            mail.edit(key, "display") {
                putJsonObject("change") { put("kind", kind); fields() }
            }
            return@submit
        }
        val apply: PhoneHome.() -> Unit = {
            command("display") {
                put("address", key)
                putJsonObject("change") { put("kind", kind); fields() }
            }
        }
        // Passive reading must not reload the active editor or reset its scroll.
        if (kind == "viewed") resident.read(apply) else resident.change(apply)
    }

    fun viewed(key: String, stamp: Long) = change(key, "viewed") { put("stamp", stamp) }
    fun move(key: String, up: Boolean) = change(key, "move") { put("up", up) }
    fun pin(key: String, value: Boolean) = change(key, "pin") { put("value", value) }
    fun mute(key: String, value: Boolean) = change(key, "mute") { put("value", value) }
    fun hide(key: String, stamp: Long?) = change(key, "hide") { put("stamp", stamp) }
    fun read(key: String, stamp: Long) = change(key, "read") { put("stamp", stamp) }
}
