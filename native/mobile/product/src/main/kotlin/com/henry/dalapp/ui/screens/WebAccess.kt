package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.WireHostAction
import com.henry.dalapp.contract.resident.WireWebEdit
import com.henry.dalapp.contract.resident.WireContactRow
import com.henry.dalapp.contract.web.DeskRights
import com.henry.dalapp.contract.web.ScannedLogin
import com.henry.dalapp.contract.web.WebStatus
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class Permission(val label: Int, val selected: (DeskRights) -> Boolean) {
    Send(R.string.web_send, DeskRights::send),
    Stop(R.string.web_access_stop, DeskRights::stop),
    Groups(R.string.web_groups, DeskRights::groups),
    Tasks(R.string.web_tasks, DeskRights::tasks),
    Files(R.string.web_files, DeskRights::files),
    Write(R.string.web_write, DeskRights::write),
    Review(R.string.web_review, DeskRights::review),
}

private suspend fun Vps.web(edit: WireWebEdit) = call(WireHostAction.Web(edit))

internal fun Vps.webAccess() {
    open(R.string.web_access, { Json.decodeFromJsonElement<WebStatus>(web(WireWebEdit.List)) }) { response ->
        WebPanel(response)
    }
}

@Composable
private fun Vps.WebPanel(status: WebStatus) {
    val site = status.origin
    val online = status.online
    if (!online) Text(stringResource(R.string.web_access_offline), color = MaterialTheme.colorScheme.error)
    if (site.isEmpty()) {
        var url by remember { mutableStateOf("") }
        SectionCard(stringResource(R.string.web_site), stringResource(R.string.web_setup)) {
            SelectionContainer { Text(status.socket) }
            OutlinedTextField(value = url, onValueChange = { url = it }, enabled = ready,
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.web_url)) })
            val address = url.trim().trimEnd('/')
            Action(R.string.web_enable, online && address.startsWith("https://") && address.length > 8) {
                confirm(R.string.web_enable, R.string.web_enable_note, address) {
                    change { web(WireWebEdit.Enable(site, address)) }
                }
            }
        }
        return
    }
    SectionCard(site, stringResource(R.string.web_visit)) {
        if (online) ScanCode(R.string.web_scan, R.string.web_rescan) { webRequest(site, it) }
        Action(R.string.web_disable) {
            confirm(R.string.web_disable, R.string.web_disable_note, site) {
                change { web(WireWebEdit.Disable(site)) }
            }
        }
    }

    val sessions = status.sessions
    if (sessions.isEmpty()) Text(stringResource(R.string.web_none))
    sessions.forEach { entry ->
        val session = entry.id
        val rights = entry.rights
        val scope = Permission.entries.filter { it.selected(rights) }.map { stringResource(it.label) }
        val expires = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(entry.expires.toLong() * 1000L))
        val title = stringResource(R.string.web_session, session.take(8))
        SectionCard(title, stringResource(R.string.web_expiry, expires)) {
            Text(entry.label)
            Text(stringResource(R.string.web_range, rights.assistants.size))
            if (scope.isNotEmpty()) Text(scope.joinToString("、"))
            Action(R.string.web_revoke) {
                confirm(R.string.web_revoke, R.string.web_revoke_note, title) {
                    change { web(WireWebEdit.Revoke(site, session)) }
                }
            }
        }
    }
}

private fun decodeCode(file: File): String {
    val input = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, input)
    check(input.outWidth > 0 && input.outHeight > 0)
    input.inJustDecodeBounds = false
    input.inSampleSize = 1
    while (maxOf(input.outWidth, input.outHeight) / input.inSampleSize > 2048) input.inSampleSize *= 2
    val image = requireNotNull(BitmapFactory.decodeFile(file.path, input))
    return try {
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        val source = RGBLuminanceSource(image.width, image.height, pixels)
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text.also {
            require(it.length <= 1024)
        }
    } finally { image.recycle() }
}

@Composable
internal fun Vps.ScanCode(label: Int, invalid: Int, scanned: (String) -> Unit) {
    val context = LocalContext.current
    var path by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var code by remember { mutableStateOf<String?>(null) }
    fun clear(photo: File?) {
        if (photo != null && photo.exists() && !photo.delete()) error = R.string.web_cleanup
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val file = path?.let(::File)
        path = null
        if (ok && file != null) {
            launch {
                try {
                    code = withContext(Dispatchers.IO) { decodeCode(file) }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { error = invalid }
                finally { clear(file) }
            }
        } else {
            error = R.string.web_cancelled
            clear(file)
        }
    }
    LaunchedEffect(code, ready) {
        val value = code ?: return@LaunchedEffect
        if (ready) {
            code = null
            scanned(value)
        }
    }
    Action(label, path == null) {
        error = 0
        try {
            val dir = File(context.cacheDir, "camera")
            check(dir.isDirectory || dir.mkdirs())
            val photo = File.createTempFile("dalapp-code-", ".jpg", dir)
            path = photo.path
            camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photo))
        } catch (_: Exception) {
            error = R.string.web_camera
            clear(path?.let(::File))
            path = null
        }
    }
    if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
}

private fun Vps.webRequest(site: String, value: String) {
    open(R.string.web_scan, {
        val request = Json.decodeFromJsonElement<ScannedLogin>(web(WireWebEdit.Scan(site, value)))
        request to people(true)
    }) { (request, contacts) ->
        val check = request.check
        val chosen = remember(check) { mutableStateListOf<String>() }
        val grants = remember(check) { mutableStateListOf<Permission>() }
        SectionCard(site, stringResource(R.string.web_verify, check)) {
            Text(request.label)
            Action(R.string.web_reject) { change(up = true) { web(WireWebEdit.Reject(site, value)) } }
        }
        SectionCard(stringResource(R.string.web_pick), stringResource(R.string.web_private)) {
            if (contacts.isEmpty()) Text(stringResource(R.string.web_empty))
            contacts.forEach { contact ->
                val assistant = contact.target.assistant
                Row {
                    Checkbox(assistant in chosen, { on ->
                        if (on) chosen.add(assistant) else chosen.remove(assistant)
                    }, enabled = ready)
                    Text(contact.name, Modifier.padding(top = 12.dp))
                }
            }
        }
        SectionCard(stringResource(R.string.web_permissions), stringResource(R.string.web_cost)) {
            Permission.entries.forEach { key ->
                Row {
                    Checkbox(key in grants, { on ->
                        if (on) grants.add(key) else grants.remove(key)
                        if (key == Permission.Files && !on) grants.remove(Permission.Write)
                    }, enabled = ready && (key != Permission.Write || Permission.Files in grants))
                    Text(stringResource(key.label), Modifier.padding(top = 12.dp))
                }
            }
            val selected = contacts.filter { it.target.assistant in chosen }
            Action(R.string.web_approve, selected.isNotEmpty()) {
                val scope = DeskRights(
                    assistants = selected.map { it.target.assistant },
                    send = Permission.Send in grants, stop = Permission.Stop in grants, write = Permission.Write in grants,
                    review = Permission.Review in grants, files = Permission.Files in grants,
                    tasks = Permission.Tasks in grants, groups = Permission.Groups in grants,
                )
                val names = selected.joinToString("、") { it.name }
                confirm(R.string.web_approve, R.string.web_approve_note, "$site\n$check\n$names") {
                    change(up = true) {
                        web(WireWebEdit.Approve(site, value, scope))
                    }
                }
            }
        }
    }
}
