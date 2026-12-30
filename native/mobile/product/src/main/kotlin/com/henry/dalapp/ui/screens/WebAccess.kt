package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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

private val webRights = listOf(
    "send" to R.string.web_send,
    "stop" to R.string.web_access_stop,
    "groups" to R.string.web_groups,
    "tasks" to R.string.web_tasks,
    "files" to R.string.web_files,
    "write" to R.string.web_write,
    "review" to R.string.web_review,
)

private suspend fun Vps.web(
    op: String, origin: String = "", fields: JsonObjectBuilder.() -> Unit = {},
) = try {
    call("web-admin", buildJsonObject {
        put("op", op)
        put("origin", origin)
        fields()
    }).jsonObject
} catch (failure: HomeFailure) {
    when {
        op == "enable" && failure.code == "invalid" -> throw HomeFailure("WEB_SITE")
        op == "scan" && failure.code == "denied" -> throw HomeFailure("WEB_WRONG_SITE")
        op in setOf("scan", "approve", "reject") && failure.code == "stale" -> throw HomeFailure("WEB_EXPIRED")
        else -> throw failure
    }
}

internal fun Vps.webAccess() {
    open(R.string.web_access, { web("list") }) { response ->
        WebPanel(response.jsonObject)
    }
}

@Composable
private fun Vps.WebPanel(status: JsonObject) {
    val site = status.string("origin")
    val online = status.on("online")
    if (!online) Text(stringResource(R.string.web_access_offline), color = MaterialTheme.colorScheme.error)
    if (site.isEmpty()) {
        var url by remember { mutableStateOf("") }
        SectionCard(stringResource(R.string.web_site), stringResource(R.string.web_setup)) {
            SelectionContainer { Text(status.string("socket")) }
            OutlinedTextField(value = url, onValueChange = { url = it }, enabled = ready,
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.web_url)) })
            val address = url.trim().trimEnd('/')
            Action(R.string.web_enable, online && address.startsWith("https://") && address.length > 8) {
                confirm(R.string.web_enable, R.string.web_enable_note, address) {
                    change { web("enable") { put("url", address) } }
                }
            }
        }
        return
    }
    SectionCard(site, stringResource(R.string.web_visit)) {
        if (online) ScanCode(R.string.web_scan, R.string.web_rescan) { webRequest(site, it) }
        Action(R.string.web_disable) {
            confirm(R.string.web_disable, R.string.web_disable_note, site) {
                change { web("disable", site) }
            }
        }
    }

    val sessions = status.rows("sessions")
    if (sessions.isEmpty()) Text(stringResource(R.string.web_none))
    sessions.forEach { entry ->
        val session = entry.string("id")
        val rights = entry.obj("rights")
        val scope = webRights.filter { rights.on(it.first) }.map { stringResource(it.second) }
        val expires = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(entry.number("expires") * 1000L))
        val title = stringResource(R.string.web_session, session.take(8))
        SectionCard(title, stringResource(R.string.web_expiry, expires)) {
            Text(entry.string("label"))
            Text(stringResource(R.string.web_range, rights.getValue("assistants").jsonArray.size))
            if (scope.isNotEmpty()) Text(scope.joinToString("、"))
            Action(R.string.web_revoke) {
                confirm(R.string.web_revoke, R.string.web_revoke_note, title) {
                    change { web("revoke", site) { put("id", session) } }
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
        val request = web("scan", site) { put("code", value) }
        val contacts = people(true)
        buildJsonObject { put("request", request); put("contacts", contacts) }
    }) { result ->
        val request = result.jsonObject.obj("request")
        val check = request.string("check")
        val contacts = result.jsonObject.rows("contacts")
        val chosen = remember(check) { mutableStateListOf<String>() }
        val grants = remember(check) { mutableStateListOf<String>() }
        SectionCard(site, stringResource(R.string.web_verify, check)) {
            Text(request.string("label"))
            Action(R.string.web_reject) { change(up = true) { web("reject", site) { put("code", value) } } }
        }
        SectionCard(stringResource(R.string.web_pick), stringResource(R.string.web_private)) {
            if (contacts.isEmpty()) Text(stringResource(R.string.web_empty))
            contacts.forEach { contact ->
                val assistant = contact.obj("target").string("assistant")
                Row {
                    Checkbox(assistant in chosen, { on ->
                        if (on) chosen.add(assistant) else chosen.remove(assistant)
                    }, enabled = ready)
                    Text(contact.string("name"), Modifier.padding(top = 12.dp))
                }
            }
        }
        SectionCard(stringResource(R.string.web_permissions), stringResource(R.string.web_cost)) {
            webRights.forEach { (key, label) ->
                Row {
                    Checkbox(key in grants, { on ->
                        if (on) grants.add(key) else grants.remove(key)
                        if (key == "files" && !on) grants.remove("write")
                    }, enabled = ready && (key != "write" || "files" in grants))
                    Text(stringResource(label), Modifier.padding(top = 12.dp))
                }
            }
            val selected = contacts.filter { it.obj("target").string("assistant") in chosen }
            Action(R.string.web_approve, selected.isNotEmpty()) {
                val scope = buildJsonObject {
                    putJsonArray("assistants") {
                        selected.forEach { add(it.obj("target").string("assistant")) }
                    }
                    webRights.forEach { (key, _) -> put(key, key in grants) }
                }
                val names = selected.joinToString("、") { it.string("name") }
                confirm(R.string.web_approve, R.string.web_approve_note, "$site\n$check\n$names") {
                    change(up = true) {
                        web("approve", site) { put("code", value); put("rights", scope) }
                    }
                }
            }
        }
    }
}
