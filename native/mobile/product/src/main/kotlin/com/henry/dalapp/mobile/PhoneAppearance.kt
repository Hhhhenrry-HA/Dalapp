package com.henry.dalapp.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.henry.dalapp.ui.components.ChatAvatarCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class PhoneAppearance(
    val nickname: String,
    val limit: Int,
    val avatarEdge: Int,
    val catalog: ChatAvatarCatalog,
)

internal suspend fun AndroidResident.appearance() = read {
    val row = command("appearance").jsonObject
    val nickname = row.string("nickname")
    val photos = row.getValue("avatars").jsonObject.mapValues { (_, value) -> portrait(value.jsonPrimitive.content) }
    PhoneAppearance(
        nickname, row.number("nickname_limit").toInt(), row.number("avatar_edge").toInt(),
        ChatAvatarCatalog(
            photos = photos,
            titles = if (nickname.isBlank()) emptyMap() else mapOf("self" to nickname),
        ),
    )
}

internal suspend fun AndroidResident.nickname(value: String) = change {
    command("set_nickname") { put("name", value) }
}

internal suspend fun AndroidResident.avatar(context: Context, address: String, uri: Uri?, edge: Int) {
    val source = uri?.let { selected -> { context.contentResolver.openInputStream(selected) } }
    saveAvatar(context, address, source, edge)
}

internal suspend fun AndroidResident.chatPhoto(context: Context, address: String, bytes: ByteArray) {
    saveAvatar(context, address, { bytes.inputStream() }, appearance().avatarEdge)
}

private suspend fun AndroidResident.saveAvatar(context: Context, address: String, source: (() -> java.io.InputStream?)?, edge: Int) {
    suspend fun publish(id: String?) = change {
        command("set_avatar") { put("address", address); put("staged", id) }
    }
    if (source == null) {
        publish(null)
        return
    }
    val id = UUID.randomUUID().toString()
    val staging = read { portrait(id, staging = true) }
    try {
        withContext(Dispatchers.IO) { cropPhoto(context, source, edge, staging) }
        publish(id)
    } finally {
        if (staging.exists() && !staging.delete()) throw IOException()
    }
}

// Decode a bounded sample off the UI thread, then pass only normalized pixels
// across the device boundary. The picker can return a non-seekable stream.
private fun cropPhoto(context: Context, open: () -> java.io.InputStream?, target: Int, staging: File) {
    val input = File.createTempFile("picked-", ".tmp", context.cacheDir)
    try {
        checkNotNull(open()).use { source ->
            input.outputStream().use { output ->
                var total = 0L
                val block = ByteArray(32 * 1024)
                while (true) {
                    val n = source.read(block)
                    if (n < 0) break
                    total += n
                    if (total > 24L * 1024 * 1024) throw IOException()
                    output.write(block, 0, n)
                }
            }
        }
        val bounds = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
        BitmapFactory.decodeFile(input.path, bounds)
        val largest = maxOf(bounds.outWidth, bounds.outHeight)
        require(minOf(bounds.outWidth, bounds.outHeight) > 0 && largest <= 65535)
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while ((largest + inSampleSize - 1) / inSampleSize > 1536) inSampleSize *= 2
        }
        val orientation = try {
            ExifInterface(input.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: IOException) { ExifInterface.ORIENTATION_NORMAL }
        val source = BitmapFactory.decodeFile(input.path, options) ?: throw IOException()
        try {
            val edge = minOf(source.width, source.height)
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
                val scale = minOf(1f, target.toFloat() / edge)
                postScale(scale, scale)
            }
            val cropped = Bitmap.createBitmap(source, (source.width-edge)/2, (source.height-edge)/2, edge, edge, transform, true)
            try {
                staging.outputStream().use { out ->
                    if (!cropped.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException()
                    out.fd.sync()
                }
            } finally { if (cropped !== source) cropped.recycle() }
        } finally { source.recycle() }
    } finally {
        if (!input.delete()) throw IOException()
    }
}
