package com.henry.dalapp.mobile

import com.henry.dalapp.agent.*
import com.henry.dalapp.contract.resident.WireFileImage
import com.henry.dalapp.contract.resident.WireToolPreview
import com.henry.dalapp.contract.resident.WireTrialDrawingHeader
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlinx.serialization.json.jsonArray

internal fun WireFileImage.drawing(name: String, length: Long) = MessageAttachment(
    name = name.substringAfterLast('/').substringBeforeLast('.') + "." + extension,
    mimeType = mime,
    sizeBytes = length,
    kind = AttachmentKind.IMAGE,
    imageIssue = image_issue?.let {
        ImageDeliveryIssue(
            requestedFormat = it.requested_format?.let(ImageFileFormat::valueOf),
            missingTransparency = it.missing_transparency == true,
            missingAnimation = it.missing_animation == true,
            unavailable = it.unavailable ?: 0,
        )
    },
)

internal class TrialDrawing(val attachment: MessageAttachment, val file: File) {
    fun discard() {
        if (!file.delete() && file.exists()) android.util.Log.w("Dalapp", "Trial image cache cleanup failed")
    }
}

internal suspend fun AndroidResident.trial(request: WireToolPreview, cache: File): List<TrialDrawing> {
    val reply = previewTool(request)
    var pending = emptyList<TrialDrawing>()
    try {
        withContext(Dispatchers.IO) { pending = reply.trialDrawings(cache) }
        return pending.also { pending = emptyList() }
    } finally { pending.forEach { it.discard() } }
}

private fun ByteArray.trialDrawings(cache: File): List<TrialDrawing> {
    val wire = ByteBuffer.wrap(this)
    val length = wire.int
    require(length in 1..wire.remaining())
    val header = ByteArray(length).also { wire.get(it) }.json().jsonArray
    val result = mutableListOf<TrialDrawing>()
    try {
        for ((i, item) in header.withIndex()) {
            val info = WireTrialDrawingHeader.read(item)
            val size = info.size
            require(size in 1..wire.remaining())
            val attachment = WireFileImage(info.mime, info.extension, info.image_issue)
                .drawing("Dalapp-${i+1}", size.toLong())
            val file = File.createTempFile("draw-", null, cache)
            result.add(TrialDrawing(attachment.copy(localPath = file.path), file))
            file.outputStream().use { it.write(this, wire.position(), size) }
            wire.position(wire.position() + size)
        }
        require(result.isNotEmpty() && !wire.hasRemaining())
        return result
    } catch (e: Exception) {
        result.forEach { it.discard() }
        throw e
    }
}
