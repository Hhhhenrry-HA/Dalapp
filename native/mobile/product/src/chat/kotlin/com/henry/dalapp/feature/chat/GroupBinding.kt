package com.henry.dalapp.feature.chat

import com.henry.dalapp.contract.resident.*

import com.henry.dalapp.agent.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import kotlinx.serialization.json.*

internal data class GroupMember(val id: String, val name: String, val device: String)
internal fun WireFormerMember.displayMember() = GroupMember(id, name, device)
internal data class GroupProfile(val title: String, val members: List<GroupMember>, val announcement: String)
internal data class GroupHeader(
    val room: Long, val revision: Long, val profile: GroupProfile, val moderated: Boolean,
    val former: List<WireFormerMember>,
)
/** A display tag is never a routing key or the recipient's position in a sorted list. */
internal fun identityMarker(id: String, peers: Collection<String>): String? {
    if (peers.none { it != id }) return null
    // The whole address participates, including the server, even for identical assistant UUIDs.
    val tag = id.hashCode()
    return if (peers.any { it != id && it.hashCode() == tag }) id else tag.toUInt().toString(36)
}

internal fun GroupMember.nameIn(roster: List<GroupMember>): String {
    val peers = roster.filter { it.name == name && it.device == device }.map { it.id }
    return identityMarker(id, peers)?.let { "$name · $it" } ?: name
}

internal fun GroupMember.labelIn(roster: List<GroupMember>): String = if (roster.any { it.id != id && it.name == name }) "${nameIn(roster)} · $device" else name

private fun WireGroupPost.member(id: String, name: String, device: String): GroupMember =
    former.orEmpty().firstOrNull { it.id == id }?.displayMember()
        ?: GroupMember(id, name, device)

internal fun WireGroupPost.sender(device: String): GroupMember? =
    author?.let { member(it, checkNotNull(author_name), device) }

internal fun WireGroupPost.members(snapshot: WireGroupSnapshot?, device: String): List<GroupMember> =
    snapshot?.members.orEmpty().map { member(it.id, it.name, device) }

internal fun WireGroupPost.mentionText(roster: List<GroupMember>) = mentions.mapNotNull { id -> roster.firstOrNull { it.id == id } }
    .joinToString("  ") { "@${it.labelIn(roster)}" }

internal class GroupBinding(
    val resident: AndroidResident,
    val device: String,
    val names: Map<String, String>,
) {
    private fun header(reply: JsonElement): GroupHeader {
        val group = WireGroup.read(reply)
        val members = group.members.map { id -> GroupMember(id, names.getValue(id), device) }
        return GroupHeader(
            group.id,
            group.revision,
            GroupProfile(group.title, members, group.announcement),
            group.moderated,
            group.former.orEmpty(),
        )
    }

    suspend fun read(room: Long) = resident.read {
        header(command(Command.Group(room)))
    }

    suspend fun save(shown: GroupHeader?, profile: GroupProfile, pairedRequest: String? = null): GroupHeader = resident.change {
        val members = profile.members.map { recipient(it.id) }
        header(command(when {
            shown != null -> Command.UpdateGroup(shown.room, shown.revision, profile.title, profile.announcement, members, shown.moderated)
            pairedRequest != null -> Command.PairedGroup(pairedRequest, profile.title, profile.announcement, members)
            else -> Command.CreateGroup(profile.title, profile.announcement, members, false)
        }))
    }

    suspend fun act(shown: GroupHeader, action: (Long, Long) -> Command) {
        resident.change { command(action(shown.room, shown.revision)) }
    }

    suspend fun page(room: Long, before: Long? = null) = resident.read {
        WireGroupPostPage.read(command(Command.Posts(room, before = before, limit = PAGE, with_cursor = true)))
    }

    suspend fun locate(room: Long, id: Long) = resident.read {
        WireGroupPostPage.read(command(Command.LocatePost(room, id, PAGE, with_cursor = true)))
    }

    suspend fun activity(room: Long) = resident.read {
        WireGroupWork.read(command(Command.GroupActivity(room)))
    }

    suspend fun usage(
        shown: GroupHeader,
        details: Boolean,
        draft: EditorDraft,
        recipients: List<String>,
        base: WireGroupHistory?,
    ): WireGroupUsage {
        val text = draft.text
        val files = draft.files
        return resident.read {
            WireGroupUsage.read(command(Command.GroupUsage(shown.room, shown.revision, details,
                WireGroupMeterDraft(text, recipients, files.map { it.wireAttachment() },
                    base))))
        }
    }

    suspend fun summaryService(seen: WireGroupStamp) = resident.read {
        val item = WireServiceEntry.read(command(Command.GroupSummaryService(seen)))
        slots.restore(checkNotNull(item.definition)).name
    }

    suspend fun compact(shown: GroupHeader, seen: WireGroupStamp) = resident.change {
        command(Command.CompactGroup(shown.room, shown.revision, recipient(seen.member),
            java.util.UUID.randomUUID().toString(), seen))
    }

    suspend fun prepareFiles(ref: TurnRef) {
        resident.change {
            command(Command.RecoverGroupFiles(recipient(ref.owner), ref.run))
        }
    }

    suspend fun send(shown: GroupHeader, draft: EditorDraft, peers: GroupPeers, plan: WireRoomPlan) {
        draft.sendGroup { snapshot ->
            val input = WireGroupInput(checkNotNull(snapshot.group).request, snapshot.text, plan.local, snapshot.files)
            if (plan.binding != null) peers.post(shown, input, plan)
            else resident.change {
                command(Command.SendGroup(shown.room, shown.revision, input))
            }
        }
    }

    suspend fun file(room: Long, post: Long, attachment: MessageAttachment) = verifiedFile(attachment.sizeBytes, attachment.sha256) { offset ->
        resident.read {
            command(Command.GroupAttachment(room, post, attachment.id, offset.toLong())).jsonArray
        }
    }

    companion object {
        const val PAGE = 32
    }
}
