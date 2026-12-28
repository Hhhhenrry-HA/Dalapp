package com.henry.dalapp.mobile

import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class Project(val id: String, val name: String, val revision: Long, val shared: Boolean) {
    constructor(item: JSONObject) : this(item.getString("id"), item.getString("name"), item.getLong("revision"), item.isNull("owner"))
}

internal class PickLocalDocument : ActivityResultContract<Array<String>, Uri?>() {
    private val open = ActivityResultContracts.OpenDocument()
    override fun createIntent(context: android.content.Context, input: Array<String>): Intent =
        open.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? {
        if (intent == null || intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) return null
        return open.parseResult(resultCode, intent)
    }
}

internal fun granted(page: PanelActivity, uri: Uri): Boolean =
    uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank() &&
        DocumentsContract.isDocumentUri(page, uri) && readPermission(page, uri)

private fun readPermission(page: PanelActivity, uri: Uri): Boolean =
    page.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED

/** Limit actual bytes, not provider metadata. Never persist access or reopen a URI after approval. */
internal suspend fun selectedBytes(input: InputStream, granted: () -> Boolean): ByteArray = withContext(Dispatchers.IO) {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(32 * 1024)
    while (true) {
        ensureActive()
        check(granted())
        val count = input.read(buffer)
        if (count < 0) break
        check(count > 0 && out.size() + count <= 8 * 1024 * 1024)
        out.write(buffer, 0, count)
    }
    check(granted())
    out.toByteArray()
}

/** A unique registration per launch prevents a late result from completing the next selection. */
internal suspend fun <I, O> PanelActivity.pick(window: AtomicBoolean, contract: ActivityResultContract<I, O>, input: I): O {
    if (picking != null || !focused(window)) throw AccessExpired()
    val result = CompletableDeferred<O>()
    val launcher = activityResultRegistry.register(UUID.randomUUID().toString(), contract) { result.complete(it) }
    picking = result
    try {
        launcher.launch(input)
        return result.await()
    } finally {
        picking = null
        launcher.unregister()
    }
}

private suspend fun Phone.prepare(who: Contact, folder: Project, filename: String): JSONObject {
    val token = request("prepare_import", who) { put("project", folder.id); put("name", filename) } as JSONObject
    if (token.getLong("revision") != folder.revision) throw Rejected("stale")
    return token
}

/** The confirmation is valid only in the window that read the snapshot, not a subsequent resume. */
internal class ImportPreview(val window: AtomicBoolean, val folder: Project, val name: String,
    private val choice: ByteArray, private val bytes: ByteArray, val photo: ImageBitmap?, private val source: Uri?) {
    val size get() = bytes.size
    suspend fun save(page: PanelActivity) {
        if (!page.focused(window)) throw AccessExpired()
        page.app.importDocument(choice, bytes) { window.get() && (source == null || granted(page, source)) }.await()
    }
}

internal suspend fun Phone.selectFile(who: Contact, folder: Project, filename: String, camera: Boolean): ImportPreview? {
    if ('/' in filename || '\\' in filename || !filename.destinationLabel()) throw Rejected("invalid")
    if (!folder.name.destinationLabel()) throw Rejected("stale")
    val launching = page.ticket()
    val original = prepare(who, folder, filename)
    val choice = original.toString().toByteArray()
    suspend fun recheck(): AtomicBoolean {
        // The result may arrive before onResume. Recheck the *original* destination
        // before opening any bytes. Do not trade it for the new grant.
        val window = snapshotFlow { page.windowTicket }.filterNotNull().first()
        if (prepare(who, folder, filename).getLong("grant") != original.getLong("grant")) throw Rejected("stale")
        return window
    }
    if (camera) return CameraOutputProvider.capture(page, { page.pick(launching, TakeLocalPhoto(), it) }) { file ->
        val window = recheck()
        withContext(Dispatchers.IO) {
            check(window.get())
            val bytes = file.inputStream().use { stream -> selectedBytes(stream, window::get) }
            ImportPreview(window, folder, filename, choice, bytes, photoPreview(bytes), null)
        }
    }
    val uri = page.pick(launching, PickLocalDocument(), arrayOf("*/*")) ?: return null
    val window = recheck()
    return withContext(Dispatchers.IO) {
        check(window.get() && granted(page, uri))
        val bytes = requireNotNull(page.contentResolver.openInputStream(uri)).use { stream ->
            selectedBytes(stream) { window.get() && readPermission(page, uri) }
        }
        ImportPreview(window, folder, filename, choice, bytes, null, uri)
    }
}
