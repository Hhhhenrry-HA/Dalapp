package com.henry.dalapp.agent

import com.henry.dalapp.agent.ProviderContent.EncodedImage
import com.henry.dalapp.agent.ProviderContent.ToolImage
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.Base64

/** A client-side allocation limit, independent of provider limits and model token estimates. */
private const val REQUEST_BYTES = 40L * 1024 * 1024

class ModelInputTooLarge internal constructor() : IllegalStateException(ProviderMessages.INPUT_TOO_LARGE)

internal fun checkRequestSize(bytes: Long) {
    if (bytes > REQUEST_BYTES) throw ModelInputTooLarge()
}

/** Plan once, after history pairing. Charge each occurrence, even for repeated paths or reused call IDs. */
internal class RequestImages(
    private val projected: List<AgentMessage>,
    private val supportsVision: Boolean,
    maxBase64Bytes: Long = ImageReplayPlan.MAX_BASE64_BYTES,
) {
    private val parts = ImageReplayPlan.select(projected, supportsVision, maxBase64Bytes) { attachment ->
        if (attachment.contentSource != null) attachment.sizeBytes
        else File(attachment.localPath).let { if (it.isFile) it.length() else -1L }
    }

    init {
        for (row in parts.asReversed()) for (part in row.asReversed()) {
            if (part.optional) continue
            when (part.omission) {
                ImageReplayPlan.Omission.UNAVAILABLE -> throw IllegalStateException(ProviderMessages.attachmentMissing(part.name))
                ImageReplayPlan.Omission.TOO_LARGE -> throw ModelInputTooLarge()
                null -> Unit
            }
        }
    }

    fun userText(index: Int): String = buildString {
        append(ProviderContent.userText(projected[index], supportsVision))
        for (part in parts[index]) part.omission?.let { append("\n").append(it.text(part.name)) }
    }

    fun userImages(index: Int) = parts[index].filter { it.included }.map(::Part)

    data class Assistant(val text: ImageReplayPlan.AssistantText, val images: List<Pair<String, EncodedImage>>)

    fun assistant(index: Int): Assistant {
        val images = ArrayList<Pair<String, EncodedImage>>()
        val omissions = ArrayList<String>()
        for (part in parts[index]) {
            val (text, encoded) = Part(part).optionalImage(part.name)
            if (encoded == null) omissions.add(text) else images.add(text to encoded)
        }
        return Assistant(ImageReplayPlan.assistantText(projected[index], omissions), images)
    }

    fun toolImages(start: Int, endExclusive: Int): List<ToolImage> = buildList {
        for (index in start until endExclusive) for (part in parts[index]) {
            val label = part.toolLabel(projected[index].toolName)
            val encoder = Part(part)
            add(if (part.optional) encoder.optionalImage(label, isOptionalImageTool(projected[index].toolName))
                else ToolImage(label, encoder.encode()))
        }
    }

    class Part(private val plan: ImageReplayPlan.Part) {
        val name get() = plan.name
        private val attachment get() = plan.attachment
        private val file = File(attachment.localPath)

        fun optionalImage(label: String, preview: Boolean = false): ToolImage {
            plan.omission?.let { return ToolImage(it.text(plan.name)) }
            return try {
                ToolImage(label, encode())
            } catch (e: java.io.IOException) {
                val missingFile = e is FileNotFoundException && !file.isFile
                val unavailablePreview = preview && attachment.contentSource != null && e !is java.io.InterruptedIOException
                if (!missingFile && !unavailablePreview) throw e
                ToolImage(ImageReplayPlan.Omission.UNAVAILABLE.text(plan.name))
            }
        }

        fun encode(): EncodedImage {
            check(plan.included)
            val size = plan.size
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
