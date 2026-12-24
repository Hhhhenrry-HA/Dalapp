package com.henry.dalapp.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.storage.photoOrientation
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

private const val MAX_SOURCE_BYTES = 24 * 1024 * 1024
private const val MAX_SOURCE_EDGE = 65_535
private const val MAX_DECODE_EDGE = 2048
private const val PORTRAIT_EDGE = 1280

/** Normalize a still photo, preserving framing and orientation but not original metadata. Call off main. */
fun preparePortrait(bytes: ByteArray): ByteArray {
    if (bytes.isEmpty() || bytes.size > MAX_SOURCE_BYTES) throw IOException("Invalid portrait source size")
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth !in 1..MAX_SOURCE_EDGE || bounds.outHeight !in 1..MAX_SOURCE_EDGE) {
        throw IOException("Invalid portrait dimensions")
    }
    val edge = maxOf(bounds.outWidth, bounds.outHeight)
    var sample = 1
    while ((edge + sample - 1) / sample > MAX_DECODE_EDGE) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        ?: throw IOException("Could not decode portrait")
    try {
        val decodedEdge = maxOf(decoded.width, decoded.height)
        if (decodedEdge !in 1..MAX_DECODE_EDGE) throw IOException("Invalid decoded portrait dimensions")
        val orientation = try {
            ExifInterface(bytes.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: IOException) { ExifInterface.ORIENTATION_NORMAL }
        val matrix = photoOrientation(orientation).apply {
            val scale = minOf(1f, PORTRAIT_EDGE.toFloat() / decodedEdge)
            postScale(scale, scale)
        }
        var pixels = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        try {
            repeat(4) {
                for (quality in listOf(90, 78, 64)) {
                    val output = ByteArrayOutputStream()
                    if (!pixels.compress(Bitmap.CompressFormat.JPEG, quality, output)) throw IOException("Could not encode portrait")
                    if (output.size() in 1..PortraitRef.MAX_BYTES) return output.toByteArray()
                }
                val smaller = Bitmap.createScaledBitmap(pixels, (pixels.width * 3 / 4).coerceAtLeast(1),
                    (pixels.height * 3 / 4).coerceAtLeast(1), true)
                if (pixels !== decoded && pixels !== smaller) pixels.recycle()
                pixels = smaller
            }
            throw IOException("Could not fit portrait within the size limit")
        } finally {
            if (pixels !== decoded) pixels.recycle()
        }
    } finally {
        decoded.recycle()
    }
}

/** Read a picker stream without trusting its reported length. The caller closes the stream. */
fun preparePortrait(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(32 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return preparePortrait(output.toByteArray())
        if (output.size() + count > MAX_SOURCE_BYTES) throw IOException("Portrait source is too large")
        output.write(buffer, 0, count)
    }
}
