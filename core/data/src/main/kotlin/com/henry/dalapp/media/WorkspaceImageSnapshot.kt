package com.henry.dalapp.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ImageFileFormat
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.matchesSignature
import com.henry.dalapp.env.ImageSnapshot
import com.henry.dalapp.storage.AttachmentStore
import com.henry.dalapp.storage.createGeneratedMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import kotlin.math.roundToInt

/** One per run. A snapshot belongs to the run until its tool receipt is durably stored. */
class WorkspaceImageSnapshot(private val store: AttachmentStore) : ImageSnapshot {
    // IO writers may still be saving other captures when the parent stores the first receipt.
    private val pending = java.util.concurrent.ConcurrentHashMap<String, File>()

    fun receiptStored(attachments: List<MessageAttachment>) {
        for (attachment in attachments) pending.remove(attachment.localPath)
    }

    /** Called after the tool loop exits, including when cancellation discarded an IO result. */
    suspend fun discardPending() {
        if (pending.isEmpty()) return
        withContext(NonCancellable + Dispatchers.IO) {
            val files = pending.values.iterator()
            while (files.hasNext()) {
                val file = files.next()
                try {
                    Files.deleteIfExists(file.toPath())
                    files.remove()
                } catch (error: IOException) {
                    java.util.logging.Logger.getLogger(WorkspaceImageSnapshot::class.java.name)
                        .log(java.util.logging.Level.WARNING, "Could not remove unclaimed media", error)
                }
            }
        }
    }

    override fun save(name: String, mime: String, bytes: ByteArray): MessageAttachment {
        require(bytes.size <= MessageAttachment.MAX_BYTES) { "Image exceeds the attachment size limit." }
        val format = ImageFileFormat.detect(bytes)
        require(format != null && format.mime == mime) { "Image format does not match the file extension." }
        val source = metadata(bytes, format)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        require(width > 0 && height > 0 && bounds.outMimeType == format.mime) { INVALID_IMAGE }
        require(width.toLong() * height <= MAX_SOURCE_PIXELS) { "Image dimensions exceed the decode limit." }

        // Subsampling before allocation keeps the decoded bitmap below about 10 MP. Scaling after
        // sampling preserves detail at the target size rather than halving an image just above it.
        val edge = maxOf(width, height)
        var sample = 1
        while (edge.toLong() > MAX_EDGE * 2L * sample) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)) { INVALID_IMAGE }
        val output = try {
            if (!source.animated && source.orientation == 1 && edge <= MAX_EDGE && bytes.size <= MAX_BYTES) {
                Encoded(format, bytes)
            } else {
                normalize(decoded, source.orientation)
            }
        } finally {
            decoded.recycle()
        }
        val displayName = if (format == output.format) name else "${name.substringBeforeLast('.')}.${output.format.ext}"
        return persist(displayName, output)
    }

    private fun normalize(decoded: Bitmap, orientation: Int): Encoded {
        var working = resize(decoded, MAX_EDGE)
        try {
            if (orientation != 1) {
                val oriented = Bitmap.createBitmap(working, 0, 0, working.width, working.height, orientationMatrix(orientation), true)
                if (working !== decoded && working !== oriented) working.recycle()
                working = oriented
            }
            // PNG preserves transparency in a transformed image, including a GIF's first frame.
            val format = if (working.hasAlpha()) ImageFileFormat.PNG else ImageFileFormat.JPEG
            val compressor = if (format == ImageFileFormat.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            while (true) {
                val buffer = ByteArrayOutputStream()
                if (!working.compress(compressor, JPEG_QUALITY, buffer)) throw IOException("Could not encode the image.")
                if (buffer.size() in 1..MAX_BYTES) return Encoded(format, buffer.toByteArray())
                val edge = maxOf(working.width, working.height)
                if (edge == 1 || buffer.size() == 0) throw IOException("Could not encode the image within the size limit.")
                val smaller = resize(working, (edge * 3 / 4).coerceAtLeast(1))
                if (working !== decoded) working.recycle()
                working = smaller
            }
        } finally {
            if (working !== decoded) working.recycle()
        }
    }

    private fun persist(name: String, output: Encoded) =
        persistMedia(name, output.format.mime, output.bytes, AttachmentKind.IMAGE, "", output.format.ext)

    /** Generated images retain the provider's original encoding; only workspace snapshots are resized. */
    fun saveGeneratedImage(name: String, mime: String, bytes: ByteArray): MessageAttachment {
        val format = requireNotNull(ImageFileFormat.entries.firstOrNull { it.mime == mime })
        return persist(name, Encoded(format, bytes))
    }

    fun saveDocument(name: String, mime: String, bytes: ByteArray): MessageAttachment {
        val suffix = name.substringAfterLast('.', "")
        return persistMedia(name, mime, bytes, AttachmentKind.BINARY, "", suffix)
    }

    fun saveVoice(name: String, mime: String, bytes: ByteArray, transcript: String): MessageAttachment =
        persistMedia(name, mime, bytes, AttachmentKind.BINARY, transcript, if (mime == "audio/wav") "wav" else "mp3")

    private fun persistMedia(name: String, mime: String, bytes: ByteArray, kind: AttachmentKind, transcript: String, extension: String): MessageAttachment {
        require(bytes.isNotEmpty() && bytes.size <= MessageAttachment.MAX_BYTES)
        val file = try {
            store.createGeneratedMedia(extension)
        } catch (failure: IOException) {
            throw IOException(SNAPSHOT_SAVE_FAILED, failure)
        }
        try {
            file.writeBytes(bytes)
            return MessageAttachment(
                name = name,
                mimeType = mime,
                localPath = file.absolutePath,
                kind = kind,
                transcript = transcript,
                sizeBytes = bytes.size.toLong(),
            ).also { pending[it.localPath] = file }
        } catch (failure: Exception) {
            try {
                Files.deleteIfExists(file.toPath())
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            throw IOException(SNAPSHOT_SAVE_FAILED, failure)
        }
    }

    private data class Encoded(val format: ImageFileFormat, val bytes: ByteArray)
}

private const val MAX_EDGE = 1568
private const val MAX_BYTES = 3_670_016 // 3.5 MiB
private const val JPEG_QUALITY = 85
private const val MAX_SOURCE_PIXELS = 64L * 1024 * 1024
private const val INVALID_IMAGE = "The image could not be decoded."
private const val SNAPSHOT_SAVE_FAILED = "Could not save the attachment."

private fun resize(bitmap: Bitmap, edgeLimit: Int): Bitmap {
    val edge = maxOf(bitmap.width, bitmap.height)
    if (edge <= edgeLimit) return bitmap
    val scale = edgeLimit.toDouble() / edge
    return Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1),
        (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
}

private fun orientationMatrix(orientation: Int): Matrix {
    val axes = when (orientation) {
        2 -> floatArrayOf(-1f, 0f, 0f, 1f)
        3 -> floatArrayOf(-1f, 0f, 0f, -1f)
        4 -> floatArrayOf(1f, 0f, 0f, -1f)
        5 -> floatArrayOf(0f, 1f, 1f, 0f)
        6 -> floatArrayOf(0f, -1f, 1f, 0f)
        7 -> floatArrayOf(0f, -1f, -1f, 0f)
        8 -> floatArrayOf(0f, 1f, -1f, 0f)
        else -> error("Invalid orientation")
    }
    return Matrix().apply { setValues(floatArrayOf(axes[0], axes[1], 0f, axes[2], axes[3], 0f, 0f, 0f, 1f)) }
}

private data class ImageMetadata(val animated: Boolean = false, val orientation: Int = 1)

private fun metadata(bytes: ByteArray, format: ImageFileFormat): ImageMetadata = when (format) {
    ImageFileFormat.GIF -> {
        require(bytes.lastOrNull()?.toInt() == 0x3b) { INVALID_IMAGE }
        ImageMetadata(animated = true)
    }
    ImageFileFormat.JPEG -> {
        require(bytes.matchesSignature(bytes.size - 2, "\u00ff\u00d9")) { INVALID_IMAGE }
        ImageMetadata(orientation = jpegOrientation(bytes))
    }
    ImageFileFormat.PNG, ImageFileFormat.WEBP -> chunkMetadata(bytes, webp = format == ImageFileFormat.WEBP)
}

/** Only the JPEG application segments before the scan can carry the orientation to apply. */
private fun jpegOrientation(bytes: ByteArray): Int {
    var index = 2
    while (index < bytes.size && bytes[index].toInt() and 0xff == 0xff) {
        // FF fill bytes may precede any marker.
        do { index++ } while (index < bytes.size && bytes[index].toInt() and 0xff == 0xff)
        require(index < bytes.size) { INVALID_IMAGE }
        val marker = bytes[index++].toInt() and 0xff
        if (marker == 0xda || marker == 0xd9) return 1
        if (marker == 0x01 || marker in 0xd0..0xd7) continue
        require(bytes.size - index >= 2) { INVALID_IMAGE }
        val length = ((bytes[index].toInt() and 0xff) shl 8) or (bytes[index + 1].toInt() and 0xff)
        require(length in 2..(bytes.size - index)) { INVALID_IMAGE }
        if (marker == 0xe1 && length >= 8 && bytes.matchesSignature(index + 2, "Exif\u0000\u0000")) {
            return exifOrientation(bytes, index + 8, index + length)
        }
        index += length
    }
    return 1
}

/** Inspect PNG (big-endian) or WebP RIFF (little-endian) chunk boundaries without loading image data. */
private fun chunkMetadata(bytes: ByteArray, webp: Boolean): ImageMetadata {
    val buffer = ByteBuffer.wrap(bytes).order(if (webp) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
    if (webp) require(buffer.getInt(4) == bytes.size - 8) { INVALID_IMAGE }
    var position = if (webp) 12 else 8
    var animated = false
    var orientation = 1
    val overhead = if (webp) 8 else 12 // WebP chunks have optional padding; PNG chunks have a CRC.
    val crc = if (webp) null else CRC32()
    while (position <= bytes.size - overhead) {
        val length = buffer.getInt(position + if (webp) 4 else 0)
        val type = position + if (webp) 0 else 4
        val payload = position + 8
        require(length in 0..(bytes.size - position - overhead)) { INVALID_IMAGE }
        val end = payload + length
        if (crc != null) {
            crc.reset()
            crc.update(bytes, type, length + 4)
            require(crc.value.toInt() == buffer.getInt(end)) { INVALID_IMAGE }
        }
        when {
            !webp && bytes.matchesSignature(type, "IEND") -> {
                require(length == 0) { INVALID_IMAGE }
                return ImageMetadata(animated, orientation)
            }
            bytes.matchesSignature(type, if (webp) "ANIM" else "acTL") -> animated = true
            bytes.matchesSignature(type, if (webp) "EXIF" else "eXIf") -> {
                val tiff = if (webp && length >= 6 && bytes.matchesSignature(payload, "Exif\u0000\u0000")) payload + 6 else payload
                orientation = exifOrientation(bytes, tiff, end)
            }
        }
        position += overhead + length + if (webp) (length and 1) else 0
    }
    require(webp && position == bytes.size) { INVALID_IMAGE }
    return ImageMetadata(animated, orientation)
}

/** IFD0 orientation is one inline SHORT in TIFF. Malformed optional metadata is not trusted. */
private fun exifOrientation(bytes: ByteArray, start: Int, end: Int): Int {
    if (end - start < 8) return 1
    val order = when {
        bytes.matchesSignature(start, "II") -> ByteOrder.LITTLE_ENDIAN
        bytes.matchesSignature(start, "MM") -> ByteOrder.BIG_ENDIAN
        else -> return 1
    }
    val tiff = ByteBuffer.wrap(bytes, start, end - start).slice().order(order)
    fun ushort(position: Int) = tiff.getShort(position).toInt() and 0xffff
    if (ushort(2) != 42) return 1
    val ifd = tiff.getInt(4)
    if (ifd !in 8..(tiff.limit() - 2)) return 1
    val entries = ushort(ifd)
    if (entries > (tiff.limit() - ifd - 2) / 12) return 1
    for (i in 0 until entries) {
        val entry = ifd + 2 + i * 12
        if (ushort(entry) == 0x112 && ushort(entry + 2) == 3 && tiff.getInt(entry + 4) == 1) {
            return ushort(entry + 8).takeIf { it in 1..8 } ?: 1
        }
    }
    return 1
}
