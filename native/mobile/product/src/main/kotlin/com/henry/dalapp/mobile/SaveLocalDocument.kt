package com.henry.dalapp.mobile

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.OutputStream

/** The system chooses a new document. A file label is only a suggested name. */
internal class SaveLocalDocument(mime: String) : ActivityResultContract<String, Result<Uri>?>() {
    private val create = ActivityResultContracts.CreateDocument(mime)
    override fun createIntent(context: Context, input: String): Intent = create.createIntent(context, input)
        .putExtra(Intent.EXTRA_LOCAL_ONLY, true)

    override fun parseResult(resultCode: Int, intent: Intent?): Result<Uri>? {
        if (resultCode == Activity.RESULT_CANCELED) return null
        // Only a cancellation is silent. Deliver errors to the caller, not the Activity callback.
        val uri = create.parseResult(resultCode, intent) ?: return Result.failure(IllegalStateException())
        if (intent == null || intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0)
            return Result.failure(SecurityException())
        return Result.success(uri)
    }
}

internal suspend fun copyAttachment(bytes: ByteArray, destination: OutputStream, allowed: () -> Boolean) =
    withContext(Dispatchers.IO) {
        var offset = 0
        while (offset < bytes.size) {
            ensureActive()
            if (!allowed()) throw SecurityException()
            val length = minOf(32 * 1024, bytes.size - offset)
            destination.write(bytes, offset, length)
            offset += length
        }
        ensureActive()
        if (!allowed()) throw SecurityException()
        destination.flush()
    }

internal suspend fun Context.saveDocument(destination: Uri, focused: () -> Boolean,
    read: suspend () -> ByteArray) {
    require(destination.scheme == ContentResolver.SCHEME_CONTENT && !destination.authority.isNullOrBlank() &&
        DocumentsContract.isDocumentUri(this, destination))
    snapshotFlow { focused() }.first { it }
    fun writable() = focused() && !getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked &&
        checkUriPermission(destination, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
    if (!writable()) throw SecurityException()
    val bytes = read()
    withContext(Dispatchers.IO) {
        if (!writable()) throw SecurityException()
        requireNotNull(contentResolver.openOutputStream(destination, "wt")).use { stream ->
            copyAttachment(bytes, stream, ::writable)
        }
    }
}
