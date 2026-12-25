package com.henry.dalapp.host

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.PRESENT_TOOL_NAME
import com.henry.dalapp.agent.PreviewKind
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.chatPreviewText
import com.henry.dalapp.agent.groupMedia
import com.henry.dalapp.agent.messagePreview
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.workspaceDeliveries
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.isGroupFileSnapshot
import com.henry.dalapp.model.WorkspacePath
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/** The client can name a committed output, not a path on the remote machine. */
@Serializable
data class HostFileRequest(
    val receiptId: String = "",
    val index: Int = -1,
    val offset: Long = 0,
    val taskRunId: String = "",
    val attachmentId: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val groupRunId: String = "",
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val handoff: HostHandoffRef? = null,
)

/** VPS issuers read through their own lane. A phone issuer presents the receipt bound at admission. */
@Serializable
data class HostHandoffRef(val runId: String, val receiptId: String, val targetId: String, val phoneOwnerId: String? = null) {
    val digest get() = contentDigest(HostWire.json.encodeToString(serializer(), this))
    override fun toString() = "HostHandoffRef(runId=$runId)"
}

fun MessageAttachment.isHandoffImage() = kind == AttachmentKind.IMAGE && isGroupMediaDescriptor()

/** Known encodings of generated images and synthesized speech. */
fun MessageAttachment.hostedMediaExtension(): String? = when (kind) {
    AttachmentKind.IMAGE -> when (mimeType) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> null
    }
    AttachmentKind.BINARY -> when (mimeType) {
        "audio/mpeg" -> "mp3"
        "audio/wav" -> "wav"
        else -> null
    }
    else -> null
}

/** Cache filenames are derived locally and never depend on a server path. */
fun MessageAttachment.hostedAttachmentExtension(): String? {
    if (localPath.isNotEmpty() || sizeBytes !in 1..MessageAttachment.MAX_BYTES ||
        id.length != 36 || runCatching { java.util.UUID.fromString(id).toString() }.getOrNull() != id) return null
    return hostedMediaExtension() ?: name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        .takeIf { it.length in 1..10 && it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' } } ?: "bin"
}

/** Only intentional deliveries from a successful matched receipt, not private reads or intermediate writes. */
fun privateChatToolProduct(receipt: AgentMessage, owner: EnvironmentKind): Pair<PreviewKind, String>? {
    if (receipt.role != MessageRole.TOOL || receipt.isError || receipt.isStreaming || receipt.privateToTurn ||
        receipt.toolStatus != ToolOutcomeStatus.SUCCEEDED || receipt.delegationSource != null) return null
    if (receipt.toolName == PRESENT_TOOL_NAME) {
        val output = workspaceDeliveries(receipt, owner).singleOrNull() ?: return null
        val name = WorkspacePath.deliverySegments(output.path)?.lastOrNull() ?: return null
        return PreviewKind.FILE to name.chatPreviewText()
    }
    val attachment = receipt.groupMedia().firstOrNull {
        owner == EnvironmentKind.LOCAL_WORKSPACE || it.copy(localPath = "").hostedAttachmentExtension() != null
    } ?: return null
    val (kind, _) = messagePreview("", attachment) ?: return null
    return kind to "" // Only the media kind is shown. Keep names, paths and transcriptions off the roster.
}

/** A group reply names complete attachments, never paths on either host. */
fun MessageAttachment.isGroupMediaDescriptor(): Boolean = !awaitingReview && hostedAttachmentExtension() != null && when {
    isGroupFileSnapshot() -> true
    hostedMediaExtension() == null || name.isBlank() || name.length > 255 || name.any { it.isISOControl() || it == '/' || it == '\\' } -> false
    kind == AttachmentKind.IMAGE -> transcript.isEmpty()
    else -> transcript.isNotBlank()
}

fun List<MessageAttachment>.validGroupMedia(): Boolean = all { it.isGroupMediaDescriptor() } && distinctBy { it.id }.size == size

@Serializable
data class HostFileChunk(val offset: Long, val size: Long, val data: String, val digest: String? = null) {
    companion object { const val BYTES = 1024 * 1024 }
    override fun toString() = "HostFileChunk(offset=$offset, size=$size)"
}

/** Write only to an unpublished staging stream. A changed or incomplete file must never be published. */
suspend fun HostFileRequest.copyTo(output: OutputStream, expectedSize: Long? = null, fetch: suspend (HostFileRequest) -> HostFileChunk) {
    require(offset == 0L)
    require(expectedSize == null || expectedSize in 0L..WorkspacePath.MAX_DELIVERY_BYTES)
    val hash = MessageDigest.getInstance("SHA-256")
    var start = 0L
    var total = 0L
    var expected: String? = null
    do {
        currentCoroutineContext().ensureActive()
        val part = fetch(copy(offset = start))
        if (start == 0L) {
            total = part.size
            check(total in 0L..WorkspacePath.MAX_DELIVERY_BYTES && (expectedSize == null || total == expectedSize))
            expected = checkNotNull(part.digest)
        }
        check(part.offset == start && part.size == total)
        val bytes = Base64.getDecoder().decode(part.data)
        check(bytes.size == minOf(HostFileChunk.BYTES, (total - start).toInt()))
        hash.update(bytes)
        output.write(bytes)
        start += bytes.size
    } while (start < total)
    check(Base64.getEncoder().encodeToString(hash.digest()) == expected)
}
