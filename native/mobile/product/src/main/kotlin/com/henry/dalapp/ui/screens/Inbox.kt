package com.henry.dalapp.ui.screens

import com.henry.dalapp.contract.resident.*

import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.mobile.PhoneHome
import com.henry.dalapp.mobile.avatar
import com.henry.dalapp.mobile.appearance
import kotlinx.serialization.json.*

internal data class InboxRow private constructor(
    val address: String, val name: String, val room: Long?, val members: Int, val run: Long?,
    val phase: String?, val active: Boolean, val attention: Boolean, val automatic: Boolean, val muted: Boolean, val pinned: Boolean,
    val hidden: Boolean, val unread: Boolean, val stamp: Long, val at: Long, val excerpt: String, val draft: String?,
    val history_epoch: Long = 0,
    val host: WireMailHost? = null, val target: WireTarget? = null,
) {
    val key get() = address
    val group get() = room != null

    companion object {
        fun local(data: JsonElement) = data.jsonArray.map { raw ->
            with(WireEntry.read(raw)) {
                InboxRow(address, name, room, members.toInt(), run, phase?.key,
                    active, attention, automatic, muted, pinned, hidden, unread, stamp, at, excerpt, draft,
                    history_epoch = history_epoch)
            }
        }

        fun remote(row: WireMailRow) = with(row) {
            InboxRow(address, name, room = null, members = 0, run = run, phase = phase?.key,
                active = active, attention = attention, automatic = false, muted = muted, pinned = pinned,
                hidden = hidden, unread = unread, stamp = stamp, at = at, excerpt = excerpt, draft = null,
                host = host, target = target)
        }
    }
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
        val reply = resident.device(WireDeviceCommand.Collaborate(
            WireDeviceRoute(account = "", windows = false), WirePeerOperation.RoomCounts
        ))
        return com.henry.dalapp.contract.resident.WireHostReply.read(reply).hostValue().jsonArray.map(WireRoomCount::read).associate { it.room to it.members }
    }

    suspend fun avatar(context: android.content.Context, key: String, uri: android.net.Uri?) {
        resident.avatar(context, key, uri, resident.appearance().avatarEdge)
    }

    private fun change(key: String, change: WireInboxChange) = submit {
        if (mail.rows.any { it.key == key }) {
            mail.edit(key, WireMailChange.Display(change))
            return@submit
        }
        val apply: PhoneHome.() -> Unit = {
            command(Command.Display(key, change))
        }
        // Passive reading must not reload the active editor or reset its scroll.
        if (change is WireInboxChange.Viewed) resident.read(apply) else resident.change(apply)
    }

    fun viewed(key: String, stamp: Long) = change(key, WireInboxChange.Viewed(stamp))
    fun move(key: String, up: Boolean) = change(key, WireInboxChange.Move(up))
    fun pin(key: String, value: Boolean) = change(key, WireInboxChange.Pin(value))
    fun mute(key: String, value: Boolean) = change(key, WireInboxChange.Mute(value))
    fun hide(key: String, stamp: Long?) = change(key, WireInboxChange.Hide(stamp))
    fun read(key: String, stamp: Long) = change(key, WireInboxChange.Read(stamp))
}
