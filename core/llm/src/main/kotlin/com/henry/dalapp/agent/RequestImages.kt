package com.henry.dalapp.agent

import com.henry.dalapp.agent.ProviderContent.EncodedImage
import com.henry.dalapp.agent.ProviderContent.ToolImage
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.Base64

/** A client-side allocation limit, independent of provider limits and model token estimates. */
private const val IMAGE_BASE64_BYTES = ((MessageAttachment.MAX_BYTES + 2) / 3) * 4
private const val REQUEST_BYTES = 40L * 1024 * 1024

class ModelInputTooLarge internal constructor() : IllegalStateException(ProviderMessages.INPUT_TOO_LARGE)

internal fun checkRequestSize(bytes: Long) {
    if (bytes > REQUEST_BYTES) throw ModelInputTooLarge()
}

/** Plan once, after history pairing. Charge each occurrence, even for repeated paths or reused call IDs. */
internal class RequestImages(
    private val projected: List<AgentMessage>,
    private val supportsVision: Boolean,
    maxBase64Bytes: Long = IMAGE_BASE64_BYTES,
) {
    private val parts = projected.map { message ->
        val images = if (message.role == MessageRole.USER) ProviderContent.images(message, supportsVision)
            else message.toolImageAttachmentsForReplay(supportsVision)
        images.map { Part(it) }
    }

    init {
        var remaining = maxBase64Bytes
        // Reserve user input first. Prefer the newest optional images and note every omission.
        for (optional in listOf(false, true)) {
            for (index in projected.indices.reversed()) {
                if (isOptional(index) != optional) continue
                for (part in parts[index].asReversed()) {
                    val size = part.size
                    if (size <= 0 && optional) continue
                    if (size < 0) throw IllegalStateException(ProviderMessages.attachmentMissing(part.name))
                    val cost = if (size > MessageAttachment.MAX_BYTES) Long.MAX_VALUE else ((size + 2) / 3) * 4
                    if (cost > remaining) {
                        if (!optional) throw ModelInputTooLarge()
                        continue
                    }
                    remaining -= cost
                    part.included = true
                }
            }
        }
    }

    private fun isOptional(index: Int) = projected[index].optionalImages ||
        (projected[index].role == MessageRole.TOOL && projected[index].toolName == READ_IMAGE_TOOL_NAME)

    fun userText(index: Int): String = buildString {
        append(ProviderContent.userText(projected[index], supportsVision))
        for (part in parts[index]) if (!part.included) append("\n").append(part.omission().text)
    }

    fun userImages(index: Int) = parts[index].filter { it.included }

    fun toolImages(start: Int, endExclusive: Int): List<ToolImage> = buildList {
        for (index in start until endExclusive) {
            for (part in parts[index]) {
                val label = "${projected[index].toolName.orEmpty()}: ${part.name}"
                add(if (isOptional(index)) part.optionalImage(label) else ToolImage(label, part.encode()))
            }
        }
    }

    class Part(private val attachment: MessageAttachment) {
        private val file = File(attachment.localPath)
        val name get() = attachment.name
        val size = if (attachment.contentSource != null) attachment.sizeBytes else if (file.isFile) file.length() else -1L
        var included = false

        private fun unavailable() = ToolImage("$name: image unavailable; it has not been supplied in this request.")
        fun omission() = if (size <= 0) unavailable() else ToolImage("$name: image too large to send; it has not been supplied in this request.")

        fun optionalImage(label: String): ToolImage {
            if (!included) return omission()
            return try {
                ToolImage(label, encode())
            } catch (e: FileNotFoundException) {
                if (file.isFile) throw e
                unavailable()
            }
        }

        fun encode(): EncodedImage {
            check(included)
            // File.readBytes() can grow the allocation past the reservation if the file is replaced.
            val bytes = attachment.contentSource?.invoke() ?: ByteArray(size.toInt()).also { buffer ->
                DataInputStream(file.inputStream()).use { input ->
                    input.readFully(buffer)
                    if (input.read() != -1) throw ModelInputTooLarge()
                }
            }
            if (bytes.size.toLong() != size) throw ModelInputTooLarge()
            return EncodedImage(attachment.mimeType, Base64.getEncoder().encodeToString(bytes))
        }
    }
}
