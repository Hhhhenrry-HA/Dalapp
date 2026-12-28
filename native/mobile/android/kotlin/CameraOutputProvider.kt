package com.henry.dalapp.mobile

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.UUID

/** TakePicture consumes the result code only. Never open a URI supplied by the camera. */
internal class TakeLocalPhoto : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent = super.createIntent(context, input).apply {
        clipData = ClipData.newRawUri(null, input)
        // AndroidX 1.13 also grants read by default. The output is a write-only sink.
        flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}

/** A camera can open one output for writing. A URI is a lookup key, never a filesystem path. */
class CameraOutputProvider : ContentProvider() {
    companion object {
        private val outputs = mutableMapOf<Uri, File>()

        // Only our process owns this private directory. On a fresh process no old
        // output is claimable, even if Android still holds an outstanding grant.
        private var swept = false
        private fun prepare(context: Context, uri: Uri): File = synchronized(outputs) {
            val directory = File(context.cacheDir, "camera-output")
            Files.createDirectories(directory.toPath())
            if (!swept) {
                for (file in checkNotNull(directory.listFiles())) {
                    if (file.isFile && file.name.startsWith("shot-") && file.extension == "jpg") {
                        Files.deleteIfExists(file.toPath())
                    }
                }
                swept = true
            }
            File.createTempFile("shot-", ".jpg", directory).also { outputs[uri] = it }
        }

        internal suspend fun <T> capture(page: PanelActivity, take: suspend (Uri) -> Boolean,
            read: suspend (File) -> T): T? {
            val uri = Uri.Builder().scheme("content").authority("${page.packageName}.camera")
                .appendPath("${UUID.randomUUID()}.jpg").build()
            var photo: File? = null
            try {
                val ok = try {
                    withContext(Dispatchers.IO) { photo = prepare(page, uri) }
                    take(uri)
                } finally {
                    synchronized(outputs) { outputs.remove(uri) }
                    page.revokeUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
                return if (ok) read(checkNotNull(photo)) else null
            } finally {
                withContext(Dispatchers.IO + NonCancellable) { photo?.let { Files.deleteIfExists(it.toPath()) } }
            }
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = synchronized(outputs) {
        if ((mode != "w" && mode != "wt") || !NotificationReply.unlocked(requireNotNull(context))) {
            throw FileNotFoundException()
        }
        val destination = outputs.remove(uri) ?: throw FileNotFoundException()
        ParcelFileDescriptor.open(destination, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE)
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, columns: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
}
