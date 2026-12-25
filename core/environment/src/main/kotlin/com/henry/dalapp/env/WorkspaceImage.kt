package com.henry.dalapp.env

import com.henry.dalapp.agent.ImageFileFormat
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ImageMetadata
import com.henry.dalapp.agent.inspectImage
import com.henry.dalapp.env.WorkspaceImage.Companion.INVALID_IMAGE
import java.io.IOException
import kotlin.math.roundToInt

/** Shared snapshot policy. A host must decode the first frame even when the input can be kept. */
class WorkspaceImage(private val name: String, mime: String, private val bytes: ByteArray) {
    val format: ImageFileFormat
    private val source: ImageMetadata

    init {
        require(bytes.size <= MessageAttachment.MAX_BYTES) { "Image exceeds the attachment size limit." }
        format = requireNotNull(ImageFileFormat.detect(bytes)?.takeIf { it.mime == mime }) {
            "Image format does not match the file extension."
        }
        source = inspectImage(bytes, format)
    }

    /** Check the full frame before allocating pixels. Decode at most twice the requested edge. */
    fun sampleSize(width: Int, height: Int): Int {
        require(width > 0 && height > 0) { INVALID_IMAGE }
        require(width.toLong() * height <= MAX_SOURCE_PIXELS) { "Image dimensions exceed the decode limit." }
        var sample = 1
        while (maxOf(width, height).toLong() > MAX_EDGE * 2L * sample) sample *= 2
        return sample
    }

    data class Encoded(val name: String, val format: ImageFileFormat, val bytes: ByteArray)

    /** Width and height are those of the sampled frame, before the EXIF transform. */
    fun snapshot(width: Int, height: Int, sample: Int, alpha: Boolean,
                 encode: (width: Int, height: Int, axes: FloatArray?, format: ImageFileFormat) -> ByteArray): Encoded {
        val edge = maxOf(width, height)
        require(width > 0 && height > 0 && edge <= MAX_EDGE * 2) { INVALID_IMAGE }
        if (format != ImageFileFormat.GIF && !source.animated && source.orientation == 1 &&
            sample == 1 && edge <= MAX_EDGE && bytes.size <= MAX_BYTES) {
            return Encoded(name, format, bytes)
        }
        val output = if (alpha) ImageFileFormat.PNG else ImageFileFormat.JPEG
        val displayName = if (format == output) name else "${name.substringBeforeLast('.')}.${output.ext}"
        val axes = orientationAxes(source.orientation)
        var limit = minOf(edge, MAX_EDGE)
        while (true) {
            val scale = limit.toDouble() / edge
            val result = encode((width * scale).roundToInt().coerceAtLeast(1),
                (height * scale).roundToInt().coerceAtLeast(1), axes, output)
            if (result.size in 1..MAX_BYTES) return Encoded(displayName, output, result)
            if (limit == 1 || result.isEmpty()) throw IOException("Could not encode the image within the size limit.")
            limit = (limit * 3 / 4).coerceAtLeast(1)
        }
    }

    companion object {
        private const val MAX_EDGE = 1568
        private const val MAX_BYTES = 3_670_016 // 3.5 MiB
        private const val MAX_SOURCE_PIXELS = 64L * 1024 * 1024
        const val JPEG_QUALITY = 85
        const val INVALID_IMAGE = com.henry.dalapp.agent.INVALID_IMAGE
        const val SAVE_FAILED = "Could not save the attachment."
    }
}

private fun orientationAxes(orientation: Int): FloatArray? = when (orientation) {
    1 -> null
    2 -> floatArrayOf(-1f, 0f, 0f, 1f)
    3 -> floatArrayOf(-1f, 0f, 0f, -1f)
    4 -> floatArrayOf(1f, 0f, 0f, -1f)
    5 -> floatArrayOf(0f, 1f, 1f, 0f)
    6 -> floatArrayOf(0f, -1f, 1f, 0f)
    7 -> floatArrayOf(0f, -1f, -1f, 0f)
    8 -> floatArrayOf(0f, 1f, -1f, 0f)
    else -> error("Invalid orientation")
}
