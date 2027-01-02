package com.henry.dalapp.agent

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class AttachmentKind {
    IMAGE,
    TEXT_DOCUMENT,
    BINARY,
}

@Serializable
data class MessageAttachment(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val mimeType: String,
    @kotlinx.serialization.Transient val localPath: String = "",
    val kind: AttachmentKind = AttachmentKind.BINARY,
    val sizeBytes: Long = 0L,
    val sha256: String = "",
    val transcript: String = "",
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val imageIssue: ImageDeliveryIssue? = null,
)
