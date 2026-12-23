package com.henry.dalapp.feature.chat

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * 为系统相机准备一个可写的临时照片地址（应用缓存 camera/，由 app 的 FileProvider 暴露）。
 * 附件导入时会复制到附件存储，所以临时照片只需短暂保留；每次拍照前清掉一小时前的旧照片，
 * 不碰可能仍在导入中的新照片。
 */
internal fun cameraCaptureUri(context: Context, pending: Set<Uri>): Uri {
    val dir = File(context.cacheDir, "camera")
    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create camera cache")
    val stale = System.currentTimeMillis() - 60 * 60 * 1000L
    val authority = "${context.packageName}.fileprovider"
    dir.listFiles()?.filter { it.isFile && it.lastModified() < stale &&
        FileProvider.getUriForFile(context, authority, it) !in pending }?.forEach { it.delete() }
    val file = File(dir, "photo-${UUID.randomUUID()}.jpg")
    return FileProvider.getUriForFile(context, authority, file)
}

/** Only camera tickets created by [cameraCaptureUri] may use this path. */
internal fun discardCameraCapture(context: Context, uri: Uri) {
    try { context.contentResolver.delete(uri, null, null) }
    catch (e: SecurityException) {
        // A failed launch can also leave a file for the next camera cache sweep.
        Log.w("CameraCapture", "Could not retire cancelled camera output", e)
    }
}
