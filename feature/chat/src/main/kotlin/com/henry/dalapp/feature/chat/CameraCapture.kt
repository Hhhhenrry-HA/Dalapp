package com.henry.dalapp.feature.chat

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * 为系统相机准备一个可写的临时照片地址（应用缓存 camera/，由 app 的 FileProvider 暴露）。
 * 附件导入时会复制到附件存储，所以临时照片只需短暂保留；每次拍照前清掉一小时前的旧照片，
 * 不碰可能仍在导入中的新照片。
 */
internal fun cameraCaptureUri(context: Context): Uri {
    val dir = File(context.cacheDir, "camera").apply { mkdirs() }
    val stale = System.currentTimeMillis() - 60 * 60 * 1000L
    dir.listFiles()?.filter { it.lastModified() < stale }?.forEach { it.delete() }
    val file = File(dir, "photo-${System.currentTimeMillis()}.jpg")
    return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
}
