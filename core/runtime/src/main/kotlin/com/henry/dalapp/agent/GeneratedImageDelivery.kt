package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

internal const val IMAGE_TOO_LARGE = "返回图片超过单个附件大小上限。"

/** Only completed provider outputs enter here, never previews or failed/cancelled streams.
 * Fetching an item may read a download URL but must never submit a generation request. */
internal suspend fun <T> deliverImages(
    sources: List<T>,
    request: ImageGenRequest,
    save: suspend (ByteArray, ImageFileFormat) -> MessageAttachment,
    note: String = "",
    read: suspend (T) -> ByteArray,
): GeneratedImageResult {
    val expected = ImageFileFormat.entries.firstOrNull { it.name.equals(request.outputFormat, ignoreCase = true) }
    val transparent = request.background.equals("transparent", ignoreCase = true)
    val delivered = mutableListOf<MessageAttachment>()
    var unavailable = 0
    var firstError: IOException? = null
    for (source in sources) {
        if (delivered.size == request.maxImages) break
        currentCoroutineContext().ensureActive()
        try {
            val bytes = read(source)
            if (bytes.size > MessageAttachment.MAX_BYTES) throw ImageServiceFailure(IMAGE_TOO_LARGE)
            val format = ImageFileFormat.detect(bytes) ?: throw ImageServiceFailure("无法识别返回的图片格式。")
            val metadata = inspectImage(bytes, format)
            val issue = ImageDeliveryIssue(
                requestedFormat = expected?.takeIf { it != format },
                missingTransparency = transparent && !metadata.hasAlpha,
                missingAnimation = expected == ImageFileFormat.GIF && !metadata.animated,
            )
            val file = save(bytes, format)
            delivered += if (issue == ImageDeliveryIssue()) file else file.copy(imageIssue = issue)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (firstError == null) firstError = e
            unavailable++
        } catch (_: IllegalArgumentException) {
            // Malformed image structure, base64 or download URL. Never copy the offending payload.
            if (firstError == null) firstError = ImageServiceFailure("返回图片不完整或无法读取，请核对服务用量。")
            unavailable++
        }
    }
    currentCoroutineContext().ensureActive()
    if (delivered.isEmpty()) throw firstError ?: ImageServiceFailure("绘图服务没有返回成图。")
    if (unavailable > 0) {
        val first = delivered.first()
        delivered[0] = first.copy(imageIssue = (first.imageIssue ?: ImageDeliveryIssue()).copy(unavailable = unavailable))
    }
    return GeneratedImageResult(delivered, note)
}

/** The receipt describes the original attachments, not the format requested from the provider. */
internal fun GeneratedImageResult.toolResult() = ToolExecutionResult(
    status = ToolOutcomeStatus.SUCCEEDED,
    contentJson = buildJsonObject {
        put("ok", true)
        put("fileName", attachment.name)
        put("fileNames", buildJsonArray { attachments.forEach { add(JsonPrimitive(it.name)) } })
        put("count", attachments.size)
        put("mimeType", attachment.mimeType)
        put("mimeTypes", buildJsonArray { attachments.forEach { add(JsonPrimitive(it.mimeType)) } })
        if (revisedPrompt.isNotBlank()) put("revisedPrompt", revisedPrompt)
        if (attachments.any { it.imageIssue != null }) put("issues", buildJsonArray {
            for (file in attachments) {
                val issue = file.imageIssue ?: continue
                add(buildJsonObject {
                    put("fileName", file.name)
                    issue.requestedFormat?.let { put("requestedFormat", it.name.lowercase()) }
                    if (issue.missingTransparency) put("missingTransparency", true)
                    if (issue.missingAnimation) put("missingAnimation", true)
                    if (issue.unavailable > 0) put("unavailable", issue.unavailable)
                })
            }
        })
    }.toString(),
    summary = if (attachments.size == 1) "已生成图片 ${attachment.name}" else "已生成 ${attachments.size} 张图片",
    attachments = attachments,
)
