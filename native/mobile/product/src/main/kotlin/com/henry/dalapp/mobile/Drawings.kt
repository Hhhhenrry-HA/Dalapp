package com.henry.dalapp.mobile

import com.henry.dalapp.agent.*
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlinx.serialization.json.*

internal fun JsonObject.drawing(name: String, length: Long) = MessageAttachment(
    name = name.substringAfterLast('/').substringBeforeLast('.') + "." + string("extension"),
    mimeType = string("mime"),
    sizeBytes = length,
    kind = AttachmentKind.IMAGE,
    imageIssue = get("imageIssue")?.let { Json.decodeFromJsonElement<ImageDeliveryIssue>(it) },
)

internal class TrialDrawing(val attachment: MessageAttachment, val file: File) {
    fun discard() {
        if (!file.delete() && file.exists()) android.util.Log.w("Dalapp", "Trial image cache cleanup failed")
    }
}

internal suspend fun AndroidResident.trial(request: JsonObject, cache: File): List<TrialDrawing> {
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
            val info = item.jsonObject
            val size = info.getValue("size").jsonPrimitive.int
            require(size in 1..wire.remaining())
            val attachment = info.drawing("Dalapp-${i+1}", size.toLong())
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
