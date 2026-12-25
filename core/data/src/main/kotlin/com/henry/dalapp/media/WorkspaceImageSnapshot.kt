package com.henry.dalapp.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.ImageFileFormat
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.env.ImageSnapshot
import com.henry.dalapp.env.WorkspaceImage
import com.henry.dalapp.storage.AttachmentStore
import com.henry.dalapp.storage.createGeneratedMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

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
        val source = WorkspaceImage(name, mime, bytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outMimeType == source.format.mime) { WorkspaceImage.INVALID_IMAGE }
        val sample = source.sampleSize(bounds.outWidth, bounds.outHeight)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)) { WorkspaceImage.INVALID_IMAGE }
        val output = try {
            source.snapshot(decoded.width, decoded.height, sample, decoded.hasAlpha()) { width, height, axes, format ->
                encode(decoded, width, height, axes, format)
            }
        } finally {
            decoded.recycle()
        }
        return persistMedia(output.name, output.format.mime, output.bytes, AttachmentKind.IMAGE, "", output.format.ext)
    }

    private fun encode(decoded: Bitmap, width: Int, height: Int, axes: FloatArray?, format: ImageFileFormat): ByteArray {
        var working = Bitmap.createScaledBitmap(decoded, width, height, true)
        try {
            if (axes != null) {
                val matrix = Matrix().apply { setValues(floatArrayOf(axes[0], axes[1], 0f, axes[2], axes[3], 0f, 0f, 0f, 1f)) }
                val oriented = Bitmap.createBitmap(working, 0, 0, width, height, matrix, true)
                if (working !== decoded && working !== oriented) working.recycle()
                working = oriented
            }
            val compressor = if (format == ImageFileFormat.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val buffer = ByteArrayOutputStream()
            if (!working.compress(compressor, WorkspaceImage.JPEG_QUALITY, buffer)) throw IOException("Could not encode the image.")
            return buffer.toByteArray()
        } finally {
            if (working !== decoded) working.recycle()
        }
    }

    /** Generated images retain the provider's original encoding; only workspace snapshots are resized. */
    fun saveGeneratedImage(name: String, mime: String, bytes: ByteArray): MessageAttachment {
        val format = requireNotNull(ImageFileFormat.entries.firstOrNull { it.mime == mime })
        return persistMedia(name, mime, bytes, AttachmentKind.IMAGE, "", format.ext)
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
            throw IOException(WorkspaceImage.SAVE_FAILED, failure)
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
            throw IOException(WorkspaceImage.SAVE_FAILED, failure)
        }
    }
}
