package com.henry.dalapp.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import java.io.IOException
import java.util.UUID

private const val AVATAR_EDGE = 384
private const val MAX_DECODE_EDGE = 1536
private const val MAX_SOURCE_EDGE = 65_535
private const val MAX_SOURCE_BYTES = 24L * 1024 * 1024

internal val photoName = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\.png")
internal fun freshAvatarName() = "${UUID.randomUUID()}.png"
internal fun requirePhotoName(name: String) { check(photoName.matches(name)) { "Invalid private photo reference" } }
internal fun discardFile(file: File) {
    if (!file.delete() && file.exists()) throw IOException("Could not remove a private chat photo")
}

/** Persist only pixels, never the picker URI, original filename or its metadata. */
internal fun prepareChatAvatar(context: Context, uri: Uri): File {
    val dir = context.noBackupFilesDir.resolve("chat-avatars")
    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Could not open private photo directory")
    val source = File.createTempFile("chat-avatar-source-", ".tmp", context.cacheDir)
    try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            source.outputStream().use { out ->
                val buffer = ByteArray(32 * 1024)
                var total = 0L
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    total += size
                    if (total > MAX_SOURCE_BYTES) throw IOException("Selected photo is too large")
                    out.write(buffer, 0, size)
                }
            }
        } ?: throw IOException("Could not open the selected photo")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        source.inputStream().use { BitmapFactory.decodeStream(it, null, bounds) }
        val sample = avatarSampleSize(bounds.outWidth, bounds.outHeight)
        val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val decoded = source.inputStream().use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("Could not decode the selected photo")
        try {
            val orientation = try {
                source.inputStream().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
            } catch (_: IOException) { ExifInterface.ORIENTATION_NORMAL } // EXIF is optional, not present in all decodable formats.
            val edge = minOf(decoded.width, decoded.height)
            if (edge <= 0 || maxOf(decoded.width, decoded.height) > MAX_DECODE_EDGE) throw IOException("Invalid photo dimensions")
            val matrix = avatarOrientation(orientation).apply {
                val scale = minOf(1f, AVATAR_EDGE.toFloat() / edge)
                postScale(scale, scale)
            }
            val pixels = Bitmap.createBitmap(decoded, (decoded.width - edge) / 2, (decoded.height - edge) / 2,
                edge, edge, matrix, true)
            try {
                val result = File.createTempFile("avatar-pending-", ".tmp", dir)
                try {
                    result.outputStream().use { out ->
                        if (!pixels.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("Could not encode the selected photo")
                        out.fd.sync()
                    }
                    return result
                } catch (e: Exception) {
                    try { discardFile(result) } catch (cleanup: IOException) { e.addSuppressed(cleanup) }
                    throw e
                }
            } finally {
                if (pixels !== decoded) pixels.recycle()
            }
        } finally { decoded.recycle() }
    } finally { discardFile(source) }
}

internal fun avatarSampleSize(width: Int, height: Int): Int {
    if (width !in 1..MAX_SOURCE_EDGE || height !in 1..MAX_SOURCE_EDGE) throw IOException("Invalid photo dimensions")
    val edge = maxOf(width, height)
    var sample = 1
    while ((edge + sample - 1) / sample > MAX_DECODE_EDGE) sample *= 2
    return sample
}

private fun avatarOrientation(orientation: Int) = Matrix().apply {
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(-90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
    }
}
