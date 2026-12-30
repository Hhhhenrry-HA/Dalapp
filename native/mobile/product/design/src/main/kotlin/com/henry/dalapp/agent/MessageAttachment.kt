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
) {
    companion object {
        /** 单个附件上限：导入时拒绝，发送给模型时同样按此判定。 */
        const val MAX_BYTES: Long = 20L * 1024 * 1024
        const val MAX_BASE64_BYTES = ((MAX_BYTES + 2) / 3) * 4
    }
}
