package com.henry.dalapp.agent

import kotlinx.serialization.Serializable

/** Snapshot of the canonical visible timeline, not a notification or an unread count. */
@Serializable
data class ChatPreview(
    val id: String,
    val createdAt: Long,
    val text: String,
    val kind: PreviewKind,
    val incoming: Int,
    val sender: String? = null,
    val lastIncomingId: String? = null,
)

@Serializable
enum class PreviewKind { TEXT, IMAGE, FILE, VOICE, VIDEO, ATTACHMENT }

const val CHAT_PREVIEW_CODE_POINTS = 160

/** Kotlin's Char.isWhitespace set, shared by the two SQLite visible-text projections. */
const val CHAT_PREVIEW_SQL_WHITESPACE = "char(9,10,11,12,13,28,29,30,31,32,160,5760,8192,8193,8194,8195,8196,8197,8198,8199,8200,8201,8202,8232,8233,8239,8287,12288)"

/** A private-chat head compared by journal position, never by writer clock. */
class ChatPreviewSelection(private var head: ChatPreview?, private var headPosition: Long,
    private var incomingPosition: Long, private var incomingId: String?, private var incoming: Int,
) {
    // Tool batches are not plain replies. Only a successful public delivery adds an incoming item.
    fun receive(position: Long, id: String, at: Long, kind: PreviewKind, text: String) {
        incoming++
        if (position > incomingPosition) {
            incomingPosition = position
            incomingId = id
        }
        if (position >= headPosition) {
            headPosition = position
            head = ChatPreview(id, at, text, kind, 0)
        }
    }

    fun preview(): ChatPreview? = head?.copy(incoming = incoming, lastIncomingId = incomingId)
}

/** Original display text, with only leading whitespace removed and length bounded. */
fun String.chatPreviewText(): String {
    val start = indexOfFirst { !it.isWhitespace() }
    if (start < 0) return ""
    var end = start
    var count = 0
    while (end < length && count++ < CHAT_PREVIEW_CODE_POINTS) {
        end += Character.charCount(Character.codePointAt(this, end))
    }
    return substring(start, end)
}

/** Display text excludes even the saved fallback words of an undelivered voice segment. */
fun ReplyLayout.writtenText(body: String): String {
    val files = parts.count { it.kind == ReplyKind.IMAGE || it.kind == ReplyKind.VOICE }
    return checkNotNull(slices(body, files)).asSequence().filter { it.kind == ReplyKind.TEXT }
        .joinToString(ReplyLayout.SEPARATOR) { it.text }
}

fun AgentMessage.writtenText(): String = expression?.writtenText(content) ?: content
fun GroupEvent.writtenText(): String = expression?.writtenText(text) ?: text

/** Search only the saved words and public filenames, not labels added to model history. */
fun AgentMessage.searchableReplyExcerpt(query: String): String? {
    fun String.matches() = contains(query, ignoreCase = true)
    if (role != MessageRole.ASSISTANT || toolCalls.isNotEmpty()) return content.takeIf { it.matches() }
    val slices = expression?.let { checkNotNull(it.slices(content, attachments.size)) }
    if (slices == null) {
        return content.takeIf { it.matches() } ?: attachments.firstNotNullOfOrNull { file ->
            if (file.isSpokenMessage()) file.transcript.takeIf { it.matches() }
            else if (file.kind == AttachmentKind.IMAGE && content.isBlank()) file.withPublicName().name.takeIf { it.matches() }
            else null
        }
    }
    return slices.firstNotNullOfOrNull { slice ->
        val part = when (slice.kind) {
            ReplyKind.TEXT, ReplyKind.VOICE_FAILED -> slice.text
            ReplyKind.IMAGE -> attachments[checkNotNull(slice.fileIndex)].withPublicName().name
            ReplyKind.VOICE -> attachments[checkNotNull(slice.fileIndex)].transcript
            ReplyKind.IMAGE_FAILED -> null
        }
        part?.takeIf { it.matches() }
    }
}

/** Metadata only: transcripts, file paths and bytes never enter the preview. */
fun messagePreview(text: String, attachment: MessageAttachment?, fallbackName: String? = null,
    layout: ReplyLayout? = null,
): Pair<PreviewKind, String>? {
    val original = (layout?.writtenText(text) ?: text).chatPreviewText()
    if (original.isNotEmpty()) return PreviewKind.TEXT to original
    if (layout != null) {
        // A replica need not carry a file descriptor to identify the delivered media type.
        val kind = when (layout.parts.firstOrNull { it.kind == ReplyKind.IMAGE || it.kind == ReplyKind.VOICE }?.kind) {
            ReplyKind.IMAGE -> PreviewKind.IMAGE
            ReplyKind.VOICE -> PreviewKind.VOICE
            else -> PreviewKind.ATTACHMENT
        }
        return kind to ""
    }
    val kind = when {
        attachment == null -> return fallbackName?.let { PreviewKind.ATTACHMENT to it.chatPreviewText() }
        attachment.kind == AttachmentKind.IMAGE || attachment.mimeType.startsWith("image/", ignoreCase = true) -> PreviewKind.IMAGE
        attachment.mimeType.startsWith("audio/", ignoreCase = true) -> PreviewKind.VOICE
        attachment.mimeType.startsWith("video/", ignoreCase = true) -> PreviewKind.VIDEO
        else -> PreviewKind.FILE
    }
    return kind to attachment.name.chatPreviewText()
}

/** A display tag is never a routing key or the recipient's position in a sorted list. */
fun identityMarker(id: String, peers: Collection<String>): String? {
    if (peers.none { it != id }) return null
    // The whole address participates, including the server, even for identical assistant UUIDs.
    val tag = id.hashCode()
    return if (peers.any { it != id && it.hashCode() == tag }) id else tag.toUInt().toString(36)
}

fun GroupMember.nameIn(roster: List<GroupMember>): String {
    val peers = roster.filter { it.name == name && it.device == device }.map { it.id }
    return identityMarker(id, peers)?.let { "$name · $it" } ?: name
}

fun GroupMember.labelIn(roster: List<GroupMember>): String =
    if (roster.any { it.id != id && it.name == name }) "${nameIn(roster)} · $device" else name

/** Each event keeps a reference to its original roster, not a copy of every member. */
fun List<GroupEvent>.rostersAtEvent(): Map<String, List<GroupMember>> {
    var members = emptyList<GroupMember>()
    return associate { event ->
        event.profile?.let { members = it.members }
        event.id to members
    }
}

fun GroupEvent.mentionText(roster: List<GroupMember>): String =
    mentions.mapNotNull { id -> roster.firstOrNull { it.id == id } }.joinToString("  ") { "@${it.labelIn(roster)}" }

/** Shared by viewport read-through and the public inbox. A mention alone is a valid sent message. */
val GroupEvent.isChatMessage: Boolean get() = profile == null && !progress &&
    (text.isNotBlank() || attachments.isNotEmpty() || attachmentNames.isNotEmpty() || mentions.isNotEmpty() || expression != null)

/** Only public messages count. Resolve names at send time, never against a later roster. */
fun GroupThread.chatPreview(): ChatPreview? {
    var latest: GroupEvent? = null
    var roster = emptyList<GroupMember>()
    var lastRoster = roster
    var incoming = 0
    var lastIncoming: String? = null
    for (event in events) {
        event.profile?.let { roster = it.members }
        if (!event.isChatMessage) continue
        latest = event
        lastRoster = roster
        if (event.sender != null) {
            incoming++
            lastIncoming = event.id
        }
    }
    val event = latest ?: return null
    val (kind, text) = messagePreview(event.text, event.attachments.firstOrNull(), event.attachmentNames.firstOrNull(), event.expression)
        ?: (PreviewKind.TEXT to event.mentionText(lastRoster).chatPreviewText())
    return ChatPreview(event.id, event.createdAt, text, kind, incoming, event.sender?.labelIn(lastRoster)?.chatPreviewText(), lastIncoming)
}

/** Receipts are ordered within one batch; the first receipt for a call wins, including failures. */
fun deliveredChatPreview(batch: AgentMessage, receipts: List<AgentMessage>): Pair<Long, String>? =
    deliveredChatText(batch, receipts)?.let { (at, text) -> at to text.chatPreviewText() }

/** Search uses the full delivery, never the tool batch's interim narration. */
fun deliveredChatText(batch: AgentMessage, receipts: List<AgentMessage>): Pair<Long, String>? {
    if (batch.role != MessageRole.ASSISTANT || batch.isError || batch.isStreaming || batch.privateToTurn ||
        batch.delegationSource != null) return null
    val matched = ToolReceipts(listOf(batch) + receipts)[batch.id]
    val delivered = batch.toolCalls.mapNotNull { call ->
        val receipt = matched[call.id]?.takeIf { it.delegationSource == null } ?: return@mapNotNull null
        val body = DeliverResponseProtocol.deliveredBodyOrNull(call, receipt) ?: return@mapNotNull null
        receipt.createdAt to body
    }
    if (delivered.isEmpty()) return null
    // Match the detail view's exact original joining and report when the batch was delivered.
    return delivered.maxOf { it.first } to delivered.joinToString("\n\n") { it.second }
}
