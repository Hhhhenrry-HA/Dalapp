package com.henry.dalapp.server

import com.henry.dalapp.agent.ImageFileFormat
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.env.ImageSnapshot
import com.henry.dalapp.env.WorkspaceImage
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream

/** Staging and receipt ownership are identical to other tool attachments. No workspace or temp paths. */
internal class ServerImageSnapshot(
    private val store: ServerStore,
    private val owner: String,
    private val runId: String,
) : ImageSnapshot {
    // The server distribution uses the stock Java 17 readers.
    override val supportsWebP get() = false

    override fun save(name: String, mime: String, bytes: ByteArray): MessageAttachment {
        val image = WorkspaceImage(name, mime, bytes)
        val output = try {
            decode(image, bytes)
        } catch (failure: IOException) {
            throw IOException(WorkspaceImage.INVALID_IMAGE, failure)
        }
        return try {
            store.saveGeneratedMedia(owner, runId, output.name, output.format.mime, output.bytes)
        } catch (failure: java.sql.SQLException) {
            throw IOException(WorkspaceImage.SAVE_FAILED, failure)
        }
    }

    private fun decode(source: WorkspaceImage, bytes: ByteArray): WorkspaceImage.Encoded {
        require(source.format != ImageFileFormat.WEBP) { WorkspaceImage.INVALID_IMAGE }
        return MemoryCacheImageInputStream(bytes.inputStream()).use { input ->
            val reader = requireNotNull(ImageIO.getImageReaders(input).asSequence().firstOrNull()) { WorkspaceImage.INVALID_IMAGE }
            try {
                require(reader.formatName.equals(source.format.name, ignoreCase = true)) { WorkspaceImage.INVALID_IMAGE }
                reader.setInput(input, true, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                val sample = source.sampleSize(width, height)
                // PNG allocates a full scanline even when subsampling a very wide, short image.
                require(width <= 65535 && height <= 65535) { WorkspaceImage.INVALID_IMAGE }
                val params = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
                var incomplete = false
                reader.addIIOReadWarningListener { _, _ -> incomplete = true }
                val frame = reader.read(0, params)
                require(!incomplete && frame.width == (width + sample - 1) / sample &&
                    frame.height == (height + sample - 1) / sample) { WorkspaceImage.INVALID_IMAGE }
                source.snapshot(frame.width, frame.height, sample, frame.colorModel.hasAlpha()) { w, h, axes, format ->
                    frame.transformed(w, h, axes, format).encodeImage(format)
                }
            } finally {
                reader.dispose()
            }
        }
    }
}

private fun BufferedImage.transformed(w: Int, h: Int, axes: FloatArray?, format: ImageFileFormat): BufferedImage {
    val swap = axes != null && axes[0] == 0f
    val type = if (format == ImageFileFormat.PNG) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
    val result = BufferedImage(if (swap) h else w, if (swap) w else h, type)
    val graphics = result.createGraphics()
    try {
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        if (axes != null) {
            val dx = if (axes[0] + axes[1] < 0) result.width.toDouble() else 0.0
            val dy = if (axes[2] + axes[3] < 0) result.height.toDouble() else 0.0
            graphics.transform(AffineTransform(axes[0].toDouble(), axes[2].toDouble(), axes[1].toDouble(), axes[3].toDouble(), dx, dy))
        }
        check(graphics.drawImage(this, 0, 0, w, h, null))
    } finally {
        graphics.dispose()
    }
    return result
}

/** Explicit memory streams keep ImageIO from spilling private frames to java.io.tmpdir. */
internal fun BufferedImage.encodeImage(format: ImageFileFormat): ByteArray {
    val writer = ImageIO.getImageWritersByMIMEType(format.mime).next()
    val bytes = ByteArrayOutputStream()
    try {
        MemoryCacheImageOutputStream(bytes).use { stream ->
            writer.output = stream
            val params = writer.defaultWriteParam
            if (format == ImageFileFormat.JPEG) {
                params.compressionMode = ImageWriteParam.MODE_EXPLICIT
                params.compressionQuality = WorkspaceImage.JPEG_QUALITY / 100f
            }
            writer.write(null, IIOImage(this, null, null), params)
        }
    } finally {
        writer.dispose()
    }
    return bytes.toByteArray()
}
