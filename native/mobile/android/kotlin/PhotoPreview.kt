package com.henry.dalapp.mobile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

/** Decode a bounded, oriented preview from the exact snapshot that will be imported. */
internal fun photoPreview(bytes: ByteArray): ImageBitmap {
    require(bytes.size >= 4 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() &&
        bytes[bytes.size - 2] == 0xff.toByte() && bytes.last() == 0xd9.toByte())
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val edge = maxOf(options.outWidth, options.outHeight)
    require(options.outMimeType == "image/jpeg" && minOf(options.outWidth, options.outHeight) > 0 &&
        edge <= 16_384 && options.outWidth.toLong() * options.outHeight <= 100_000_000)
    val orientation = bytes.inputStream().use {
        ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }
    val transform = Matrix().apply {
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
    options.inJustDecodeBounds = false
    options.inScaled = false
    options.inSampleSize = 1
    while (edge > 768 * options.inSampleSize) options.inSampleSize *= 2
    val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    require(maxOf(image.width, image.height) <= 768)
    val preview = Bitmap.createBitmap(image, 0, 0, image.width, image.height, transform, true)
    if (image !== preview) image.recycle()
    return preview.asImageBitmap()
}
