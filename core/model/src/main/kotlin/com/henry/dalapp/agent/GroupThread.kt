package com.henry.dalapp.agent

import kotlinx.serialization.Serializable
import java.util.UUID

/** id is the device-qualified assistant key. Names are snapshots, never routing keys. */
@Serializable
data class GroupMember(val id: String, val name: String, val device: String)

@Serializable
data class GroupProfile(val title: String, val members: List<GroupMember>, val announcement: String = "")

/** Only the phone creates public events. A profile replaces the roster from this position onward. */
@Serializable
data class GroupEvent(
    val id: String = UUID.randomUUID().toString(),
    val profile: GroupProfile? = null,
    val sender: GroupMember? = null,
    val text: String = "",
    val mentions: List<String> = emptyList(),
    val replyTo: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val attachments: List<MessageAttachment> = emptyList(),
    val attachmentNames: List<String> = emptyList(),
    val triggerId: String? = null,
    /** Public voice text in the VPS projection, where the attachments themselves are absent. */
    val voiceTranscripts: List<String> = emptyList(),
    /** Device-qualified members explicitly authorized to receive this user event's actual files. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val remoteAttachmentRecipients: List<String> = emptyList(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val progress: Boolean = false,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val expression: ReplyLayout? = null,
)

const val MAX_GROUP_OUTPUT_BYTES = 512 * 1024

/** Keep the private work ID addressable independently of its public announcement. */
fun groupProgressId(workId: String): String = UUID.nameUUIDFromBytes("group-progress:$workId".encodeToByteArray()).toString()

/** A null body acknowledges an oversized step without publishing it or blocking subsequent steps. */
@Serializable
data class GroupProgress(val id: String, val text: String?, val createdAt: Long) {
    fun bounded(): GroupProgress = when {
        text == null -> this
        text.length > MAX_GROUP_OUTPUT_BYTES ||
            AgentJson.encodeToString(GroupProgress.serializer(), this).encodeToByteArray().size > MAX_GROUP_OUTPUT_BYTES -> copy(text = null)
        else -> this
    }

    fun event(sender: GroupMember, triggerId: String) = GroupEvent(
        id = id, sender = sender, triggerId = triggerId, text = requireNotNull(text), createdAt = createdAt, progress = true,
    )
}

fun GroupEvent.publicVoiceTranscripts(): List<String> = when {
    sender == null || profile != null -> emptyList()
    attachments.isEmpty() -> voiceTranscripts
    else -> attachments.mapNotNull { file ->
        file.transcript.takeIf { file.isSpokenMessage() }
    }.distinct()
}

@Serializable
data class GroupThread(val id: String, val events: List<GroupEvent>) {
    val profile: GroupProfile get() = checkNotNull(events.last { it.profile != null }.profile)
}

/** Private records are anchored AFTER the public prefix actually seen, even if others speak mid-turn. */
@Serializable
data class GroupWork(val after: String, val records: List<AgentMessage>)

@Serializable
data class GroupInput(val thread: GroupThread, val memberId: String, val triggerId: String) {
    /** Transport authorization is independent of the public transcript and carries no historical files. */
    fun authorizedAttachments(): List<MessageAttachment> = thread.events.single { it.id == triggerId }
        .takeIf { it.profile == null && it.sender == null && memberId in it.mentions && memberId in it.remoteAttachmentRecipients }
        ?.attachments.orEmpty().map { it.withPublicName() }
}

/** Replica content is independent of which member is called or authorized to download a file. */
fun GroupEvent.groupReplicaProjection() = copy(
    attachments = emptyList(),
    attachmentNames = publicFileNames(),
    voiceTranscripts = publicVoiceTranscripts(),
    remoteAttachmentRecipients = emptyList(),
)

@Serializable
data class GroupOutput(
    val text: String,
    val mentions: List<String>,
    val replyTo: String? = null,
    val attachments: List<MessageAttachment> = emptyList(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val expression: ReplyLayout? = null,
)

fun GroupProfile.isValid() = title.isNotBlank() && members.isNotEmpty() &&
    members.all { it.id.isNotBlank() && it.name.isNotBlank() && it.device.isNotBlank() } &&
    members.map { it.id }.distinct().size == members.size

/** Checks only committed predecessors. A mention may trigger at most one reply by each member. */
class GroupHistory {
    private var roster = emptyMap<String, GroupMember>()
    private val seen = mutableMapOf<String, GroupEvent>()
    private val answered = mutableSetOf<Pair<String, String>>()
    val members get() = roster.keys

    fun append(event: GroupEvent): Boolean {
        if (runCatching { UUID.fromString(event.id).toString() }.getOrNull() != event.id || event.id in seen) return false
        val profile = event.profile
        val sender = event.sender
        val trigger = event.triggerId
        if (event.progress && (sender == null || event.mentions.isNotEmpty() || event.replyTo != null ||
                event.attachments.isNotEmpty() || event.attachmentNames.isNotEmpty())) return false
        if (!event.validExpression()) return false
        val recipients = event.remoteAttachmentRecipients
        if (recipients.isNotEmpty() && (profile != null || sender != null ||
                event.attachments.isEmpty() && event.attachmentNames.isEmpty() ||
                recipients.toSet().size != recipients.size || !event.mentions.containsAll(recipients))) return false
        val transcripts = event.voiceTranscripts
        if (transcripts.isNotEmpty() && (profile != null || sender == null || event.attachments.isNotEmpty() ||
                event.attachmentNames.isEmpty() || transcripts.any(String::isBlank) || transcripts.toSet().size != transcripts.size)) return false
        if (profile != null) {
            if (!profile.isValid() || sender != null || trigger != null || event.text.isNotEmpty() ||
                event.mentions.isNotEmpty() || event.replyTo != null || event.attachments.isNotEmpty() ||
                event.attachmentNames.isNotEmpty()) return false
            roster = profile.members.associateBy { it.id }
        } else {
            if (members.isEmpty() || event.mentions.toSet().size != event.mentions.size ||
                !members.containsAll(event.mentions) || (event.replyTo != null && seen[event.replyTo]?.let { it.profile == null } != true)) return false
            if (sender == null) {
                if (trigger != null) return false
            } else {
                if (sender != roster[sender.id] || sender.id in event.mentions || trigger == null ||
                    (event.text.isBlank() && event.attachments.isEmpty() && event.attachmentNames.isEmpty()) ||
                    sender.id !in seen[trigger]?.mentions.orEmpty()) return false
                val turn = sender.id to trigger
                if (turn in answered) return false
                if (!event.progress) answered.add(turn)
            }
        }
        seen[event.id] = event
        return true
    }
}
