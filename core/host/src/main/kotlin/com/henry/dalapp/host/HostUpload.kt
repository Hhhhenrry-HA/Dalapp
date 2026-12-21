package com.henry.dalapp.host

import com.henry.dalapp.agent.attachmentKind
import com.henry.dalapp.agent.MessageAttachment
import kotlinx.serialization.Serializable
import java.util.Base64
import java.util.UUID

fun hostAttachmentName(name: String): String = name.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }
    .joinToString("").take(160).trim().takeUnless { it.isBlank() || it == "." || it == ".." } ?: "attachment"

/** A completed attachment bound to the authenticated server, assistant and run by the receiver. */
@Serializable
data class HostAttachmentRef(val id: String, val name: String, val mime: String, val size: Long, val sha256: String) {
    fun valid(): Boolean = id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false) &&
        name.length in 1..160 && name != "." && name != ".." && name == name.trim() &&
        name.none { it == '/' || it == '\\' || it.isISOControl() } &&
        mime.length in 3..100 && MIME.matches(mime) && size in 1..MessageAttachment.MAX_BYTES &&
        sha256.length == 44 && runCatching {
            val bytes = Base64.getDecoder().decode(sha256)
            bytes.size == 32 && Base64.getEncoder().encodeToString(bytes) == sha256
        }.getOrDefault(false)

    fun attachment(localPath: String = ""): MessageAttachment = MessageAttachment(id, name, mime, localPath, attachmentKind(name, mime), size)

    private companion object { val MIME = Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+") }
}

/** Offset strictly identifies a block. Empty data is a status probe, never a write. */
@Serializable
data class HostUpload(val ref: HostAttachmentRef, val offset: Long = 0, val data: String = "") {
    override fun toString() = "HostUpload(offset=$offset)"
    companion object {
        val BYTES get() = HostFileChunk.BYTES
        const val MAX_FILES = 10
        const val MAX_BATCH_BYTES = 40L * 1024 * 1024
    }
}

@Serializable
data class HostUploadReceipt(val nextOffset: Long, val complete: Boolean)
