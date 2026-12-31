package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal data class GroupMember(val id: String, val name: String, val device: String)
internal data class FormerMember(val member: GroupMember, val server: String, val assistant: String)
internal data class GroupProfile(val title: String, val members: List<GroupMember>, val announcement: String)
internal data class GroupHeader(
    val room: Long, val revision: Long, val profile: GroupProfile, val moderated: Boolean,
    val former: List<FormerMember>,
)
@kotlinx.serialization.Serializable
internal data class GroupActivity(
    val running: Boolean,
    val editable: Boolean,
    val active: List<JsonObject>,
    val waiting: List<String>,
    val recoverable: List<JsonObject>,
)
internal data class GroupEvent(
    val id: Long,
    val profile: GroupProfile?,
    val sender: GroupMember?,
    val text: String,
    val mentions: List<String>,
    val unavailable: List<String>,
    val roster: List<GroupMember>,
    val replyTo: Long?,
    val delivery: Long?,
    val attachments: List<MessageAttachment>,
    val mirrored: Boolean,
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

internal fun GroupEvent.mentionText() = mentions.mapNotNull { id -> roster.firstOrNull { it.id == id } }
    .joinToString("  ") { "@${it.labelIn(roster)}" }

internal class GroupBinding(
    val resident: AndroidResident,
    val device: String,
    val names: Map<String, String>,
) {
    private fun JsonObject.formerMembers() = get("former")?.jsonArray.orEmpty().map { entry ->
        val item = entry.jsonObject
        FormerMember(
            GroupMember(item.string("id"), item.string("name"), item.string("device")),
            item.string("server"), item.string("assistant")
        )
    }

    private fun JsonObject.header(): GroupHeader {
        val members = getValue("members").jsonArray.map { entry ->
            val id = entry.jsonPrimitive.content
            GroupMember(id, names.getValue(id), device)
        }
        return GroupHeader(
            number("id"),
            number("revision"),
            GroupProfile(string("title"), members, string("announcement")),
            flag("moderated"),
            formerMembers(),
        )
    }

    suspend fun read(room: Long) = resident.read {
        command("group") { put("room", room) }.jsonObject.header()
    }

    private fun JsonObjectBuilder.reference(shown: GroupHeader) {
        put("room", shown.room)
        put("revision", shown.revision)
    }

    suspend fun save(shown: GroupHeader?, profile: GroupProfile, pairedRequest: String? = null): GroupHeader = resident.change {
        val action = when {
            shown != null -> "update_group"
            pairedRequest != null -> "paired_group"
            else -> "create_group"
        }
        command(action) {
            if (shown != null) reference(shown)
            put("title", profile.title)
            put("announcement", profile.announcement)
            if (pairedRequest != null) put("request", pairedRequest) else put("moderated", shown?.moderated ?: false)
            putJsonArray("members") { profile.members.forEach { add(target(it.id)) } }
        }.jsonObject.header()
    }

    suspend fun act(shown: GroupHeader, action: String) {
        resident.change { command(action) { reference(shown) } }
    }

    private fun event(entry: JsonObject): GroupEvent = with(entry) {
        val former = formerMembers().associate { it.member.id to it.member }
        fun member(id: String, name: String) = former[id] ?: GroupMember(id, name, device)
        fun JsonObject.roster() = getValue("members").jsonArray.map {
            member(it.jsonObject.string("id"), it.jsonObject.string("name"))
        }
        val body = string("body")
        val profile = if (!flag("profile")) null else Json.parseToJsonElement(body).jsonObject.run {
            GroupProfile(string("title"), roster(), string("announcement"))
        }
        val author = getValue("author").jsonPrimitive.contentOrNull
        GroupEvent(
            number("id"), profile,
            author?.let { member(it, string("author_name")) }, body,
            getValue("mentions").jsonArray.map { it.jsonPrimitive.content },
            get("unavailable")?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
            (get("roster") as? JsonObject)?.roster().orEmpty(),
            getValue("reply_to").jsonPrimitive.longOrNull,
            getValue("delivery_run").jsonPrimitive.longOrNull?.takeIf { flag("has_parts") },
            get("files")?.let { Json.decodeFromJsonElement<List<MessageAttachment>>(it) }.orEmpty(),
            get("mirrored") == JsonPrimitive(true)
        )
    }

    suspend fun page(room: Long, before: Long? = null) = resident.read {
        command("posts") {
            put("room", room)
            if (before != null) put("before", before)
            put("limit", PAGE)
        }.jsonArray.map { event(it.jsonObject) }
    }

    suspend fun locate(room: Long, id: Long) = resident.read {
        command("locate_post") {
            put("room", room)
            put("id", id)
            put("limit", PAGE)
        }.jsonArray.map { event(it.jsonObject) }
    }

    suspend fun activity(room: Long) = resident.read {
        Json.decodeFromJsonElement<GroupActivity>(command("group_activity") { put("room", room) })
    }

    suspend fun usage(
        shown: GroupHeader,
        details: Boolean,
        draft: EditorDraft,
        recipients: List<String>,
        base: JsonObject?,
    ): GroupUsage {
        val text = draft.text
        val files = draft.files
        return resident.read {
            Json.decodeFromJsonElement<GroupUsage>(command("group_usage") {
                reference(shown)
                put("details", details)
                putJsonObject("draft") {
                    put("body", text)
                    put("files", ResidentJson.encodeToJsonElement(files))
                    put("mentions", Json.encodeToJsonElement(recipients))
                    if (base != null && !details) put("base", base)
                }
            })
        }
    }

    suspend fun summaryService(seen: JsonObject) = resident.read {
        val item = command("service_definition") { put("service", seen.string("service")) }.jsonObject
        check(item.number("revision") == seen.number("revision"))
        slots.restore(item.getValue("definition").jsonObject).name
    }

    suspend fun compact(shown: GroupHeader, seen: JsonObject) = resident.change {
        command("compact_group") {
            reference(shown)
            put("target", target(seen.string("member")))
            put("request", java.util.UUID.randomUUID().toString())
            put("seen", seen)
        }.jsonPrimitive.long
    }

    suspend fun prepareFiles(ref: TurnRef) {
        resident.change {
            command("recover_group_files") {
                put("target", target(ref.owner))
                put("run", ref.run)
            }
        }
    }

    suspend fun send(shown: GroupHeader, draft: EditorDraft, request: String, recipients: List<String>,
                     peers: GroupPeers, remote: List<String>) {
        draft.sending()
        val text = draft.text
        val files = ResidentJson.encodeToJsonElement(draft.files)
        withContext(NonCancellable) {
            val input = resident.read {
                buildJsonObject {
                    put("request", request)
                    put("body", text)
                    put("files", files)
                    putJsonArray("mentions") { recipients.forEach { add(target(it)) } }
                }
            }
            if (remote.isNotEmpty()) peers.post(shown, input, remote)
            else resident.change {
                command("send_group") {
                    reference(shown)
                    put("input", input)
                }
            }
            if (draft.group?.string("request") == request) draft.detach()
        }
    }

    suspend fun file(room: Long, post: Long, attachment: MessageAttachment) = verifiedFile(attachment.sizeBytes, attachment.sha256) { offset ->
        resident.read {
            command("group_attachment") {
                put("room", room)
                put("post", post)
                put("id", attachment.id)
                put("offset", offset)
            }.jsonArray
        }
    }

    companion object {
        const val PAGE = 32
    }
}
