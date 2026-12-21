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
)

fun GroupEvent.publicVoiceTranscripts(): List<String> = when {
    sender == null || profile != null -> emptyList()
    attachments.isEmpty() -> voiceTranscripts
    else -> attachments.mapNotNull { file ->
        file.transcript.takeIf { it.isNotBlank() && file.kind == AttachmentKind.BINARY &&
            (file.mimeType == "audio/mpeg" || file.mimeType == "audio/wav") }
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
        ?.attachments.orEmpty()

    fun forServer() = copy(thread = thread.copy(events = thread.events.map { event ->
        event.copy(attachments = emptyList(),
            attachmentNames = if (event.attachments.isEmpty()) event.attachmentNames else event.attachments.map { it.name },
            voiceTranscripts = event.publicVoiceTranscripts(),
            remoteAttachmentRecipients = if (event.id == triggerId && memberId in event.remoteAttachmentRecipients)
                listOf(memberId) else emptyList())
    }))
}

@Serializable
data class GroupOutput(
    val text: String,
    val mentions: List<String>,
    val replyTo: String? = null,
    val attachments: List<MessageAttachment> = emptyList(),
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
                    sender.id !in seen[trigger]?.mentions.orEmpty() || !answered.add(sender.id to trigger)) return false
            }
        }
        seen[event.id] = event
        return true
    }
}
