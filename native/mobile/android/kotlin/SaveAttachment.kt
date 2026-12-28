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
import androidx.compose.ui.platform.WindowInfo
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
            if (!allowed()) throw AccessExpired()
            val length = minOf(32 * 1024, bytes.size - offset)
            destination.write(bytes, offset, length)
            offset += length
        }
        ensureActive()
        if (!allowed()) throw AccessExpired()
        destination.flush()
    }

internal suspend fun Phone.saveAttachment(reply: PrivateReply, part: ReplyPart.Attachment, focus: WindowInfo): Boolean {
    val mime = if (part.file.kind == "text") "text/plain" else "application/octet-stream"
    val destination = page.pick(page.ticket(), SaveLocalDocument(mime), part.file.path.substringAfterLast('/'))
        ?.getOrThrow() ?: return false
    check(destination.scheme == ContentResolver.SCHEME_CONTENT && !destination.authority.isNullOrBlank() &&
        DocumentsContract.isDocumentUri(page, destination))
    // Picking a destination can pause the Activity. Read from the original
    // receipt only after the same user returns, never from the latest file.
    val window = snapshotFlow { page.windowTicket?.takeIf { focus.isWindowFocused } }.filterNotNull().first()
    fun writable(): Boolean {
        if (!window.get() || !focus.isWindowFocused || !NotificationReply.unlocked(page)) return false
        if (page.checkUriPermission(destination, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION) !=
            PackageManager.PERMISSION_GRANTED) throw SecurityException()
        return true
    }
    if (!page.focused(window) || !writable()) throw AccessExpired()
    val bytes = reply.download(this, part)
    if (!page.focused(window)) throw AccessExpired()
    withContext(Dispatchers.IO) {
        if (!writable()) throw AccessExpired()
        requireNotNull(page.contentResolver.openOutputStream(destination, "w")).use { stream ->
            copyAttachment(bytes, stream, ::writable)
        }
    }
    return true
}
