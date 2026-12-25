package com.henry.dalapp.agent

import kotlinx.serialization.Serializable

/** One public reply. Text and successful files belong to the message, never to the layout. */
@Serializable
enum class ReplyKind { TEXT, IMAGE, VOICE, IMAGE_FAILED, VOICE_FAILED }

@Serializable
enum class MediaFailure(val explanation: String) {
    AUTHORIZATION("请检查服务密钥与权限。"), BALANCE("请检查服务余额。"), BUSY("服务繁忙，请先核对用量。"),
    STORAGE("保存失败，请检查可用空间及服务用量。"), REJECTED("服务没有接受请求，请检查设置。"),
    INVALID_KEY("服务报告密钥无效，请核对绘图服务的密钥。"),
    EXPIRED_KEY("服务报告密钥已过期，请更新密钥。"),
    AUTHENTICATION("鉴权未通过，请核对绘图接口地址、密钥和服务要求的鉴权方式。"),
    PERMISSION("访问被拒绝，请核对账号和模型权限。"),
    BILLING("计费设置异常，请检查账户的计费状态。"),
    QUOTA("配额已用尽，请检查用量和配额上限。"),
    RATE_LIMIT("请求触发限流，请检查请求频率和用量。"),
    MODEL_NOT_FOUND("服务找不到该模型，请核对模型名称。"),
    MODEL_UNAVAILABLE("该模型暂不可用，请检查模型状态。"),
    CHANNEL("绘图渠道不可用，请检查中转站的渠道配置。"),
    UPSTREAM_AUTH("上游鉴权失败，请联系中转站检查上游凭据。"),
    UPSTREAM("上游服务异常，请检查中转站的上游状态。"),
}

@Serializable
data class ReplyPart(val kind: ReplyKind, val length: Int = 0, val failure: MediaFailure? = null)

data class ReplySlice(val kind: ReplyKind, val text: String = "", val fileIndex: Int? = null, val failure: MediaFailure? = null)

@Serializable
data class ReplyLayout(val parts: List<ReplyPart>) {
    companion object {
        const val MAX_PARTS = 12
        const val SEPARATOR = "\n\n"
    }

    /** Walk both streams only once. Indices survive file ID remapping and remote descriptor downloads. */
    fun slices(text: String, fileCount: Int): List<ReplySlice>? {
        if (parts.size !in 1..MAX_PARTS) return null
        var offset = 0
        var file = 0
        var images = 0
        var voices = 0
        val slices = ArrayList<ReplySlice>(parts.size)
        for ((kind, length, failure) in parts) {
            if (failure != null && kind != ReplyKind.IMAGE_FAILED && kind != ReplyKind.VOICE_FAILED) return null
            if (kind == ReplyKind.IMAGE || kind == ReplyKind.IMAGE_FAILED) images++
            if (kind == ReplyKind.VOICE || kind == ReplyKind.VOICE_FAILED) voices++
            if (kind == ReplyKind.TEXT || kind == ReplyKind.VOICE_FAILED) {
                if (offset > 0) {
                    if (!text.startsWith(SEPARATOR, offset)) return null
                    offset += SEPARATOR.length
                }
                if (length !in 1..(text.length - offset)) return null
                val body = text.substring(offset, offset + length)
                if (body.isBlank()) return null
                slices += ReplySlice(kind, body, failure = failure)
                offset += length
            } else {
                if (length != 0) return null
                val index = if (kind == ReplyKind.IMAGE_FAILED) null else file++
                slices += ReplySlice(kind, fileIndex = index, failure = failure)
            }
        }
        return slices.takeIf { offset == text.length && file == fileCount && (text.isNotBlank() || file > 0) &&
            images <= 1 && voices <= 1 && images + voices > 0 }
    }

    fun valid(text: String, files: List<MessageAttachment>): Boolean {
        val sequence = slices(text, files.size) ?: return false
        return sequence.all { slice ->
            val item = files[slice.fileIndex ?: return@all true]
            when (slice.kind) {
                ReplyKind.IMAGE -> item.kind == AttachmentKind.IMAGE && item.transcript.isEmpty()
                ReplyKind.VOICE -> item.isSpokenMessage()
                else -> false
            }
        } && files.distinctBy { it.id }.size == files.size
    }
}

fun MessageAttachment.isSpokenMessage() = transcript.isNotBlank() && kind == AttachmentKind.BINARY &&
    (mimeType == "audio/mpeg" || mimeType == "audio/wav")

val AgentMessage.hasExpression: Boolean get() = expression != null
fun AgentMessage.validExpression(): Boolean = expression?.let {
    role == MessageRole.ASSISTANT && toolCalls.isEmpty() && toolCallId == null && providerPayloadJson == null &&
        it.valid(content, attachments)
} ?: true

/** Group replicas carry public file names and the spoken words, never the private file references. */
fun GroupEvent.validExpression(): Boolean {
    val layout = expression ?: return true
    if (sender == null || profile != null || progress) return false
    if (attachments.isNotEmpty()) return layout.valid(text, attachments)
    val slices = layout.slices(text, attachmentNames.size) ?: return false
    return slices.count { it.kind == ReplyKind.VOICE } == voiceTranscripts.size
}

private fun ReplyLayout.describe(text: String, names: List<String>, spoken: List<String>): String {
    val visible = requireNotNull(slices(text, names.size))
    return visible.joinToString(ReplyLayout.SEPARATOR) { slice -> when (slice.kind) {
        ReplyKind.TEXT, ReplyKind.VOICE_FAILED -> slice.text
        ReplyKind.IMAGE -> "[Image: ${names[requireNotNull(slice.fileIndex)]}]"
        ReplyKind.VOICE -> "[Voice] ${spoken.single()}"
        ReplyKind.IMAGE_FAILED -> "[Image not delivered]"
    } }
}

fun AgentMessage.expressionText(): String {
    val names = attachments.map { it.withPublicName().name }
    expression?.let { return it.describe(content, names, attachments.filter { f -> f.isSpokenMessage() }.map { f -> f.transcript }) }
    if (content.isNotBlank() || attachments.isEmpty()) return content
    return attachments.mapIndexed { index, file -> when {
        file.isSpokenMessage() -> "[Voice] ${file.transcript}"
        file.kind == AttachmentKind.IMAGE -> "[Image: ${names[index]}]"
        else -> "[File: ${names[index]}]"
    } }.joinToString(ReplyLayout.SEPARATOR)
}

fun GroupEvent.expressionText(): String = expression?.describe(text, publicFileNames(), publicVoiceTranscripts()) ?: text
