package com.henry.dalapp.mobile

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch

@Composable internal fun HomePanel(page: PanelActivity) {
    var opened by remember { mutableStateOf<Phone?>(null) }
    var create by remember { mutableStateOf<Boolean?>(null) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        try { create = page.app.needsCreation().await() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val phone = opened
            if (phone != null) Directory(phone) else {
                Spacer(Modifier.weight(1f))
                Text(stringResource(R.string.mobile_name), style = MaterialTheme.typography.titleLarge)
                if (create == true && !error) Text(stringResource(R.string.panel_new_home))
                if (error) Problem(R.string.panel_failed)
                if (create == null && !error || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (create != null) Button(modifier = Modifier.action(PanelAction.OPEN), enabled = page.foreground, onClick = {
                    busy = true
                    scope.launch {
                        try { opened = Phone.open(page, create == true) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = true; create = false }
                        finally { busy = false }
                    }
                }) { Text(stringResource(if (create == true) R.string.panel_create_home else R.string.panel_open)) }
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable internal fun Problem(id: Int) {
    Text(stringResource(id), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

@Composable private fun ColumnScope.Directory(phone: Phone) {
    val page = phone.page
    var current by remember { mutableStateOf<Contact?>(null) }
    var rows by remember { mutableStateOf(emptyList<Contact>()) }
    var more by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var wake by remember { mutableStateOf(false) }
    var quick by remember { mutableStateOf(false) }
    var stopping by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = 0
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = R.string.panel_failed }
            finally { busy = false }
        }
    }
    suspend fun load(after: String = "") {
        val batch = phone.contacts(after)
        rows = if (after.isEmpty()) batch else rows + batch
        more = batch.size == 32
    }
    var allowWake by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) allowWake = true else error = R.string.panel_denied
    }
    val window = page.windowTicket
    val arrivals by page.app.arrivals.changes.collectAsState()
    LaunchedEffect(current, window, allowWake, arrivals) {
        // A permission result can arrive before onResume. Never reuse the pre-dialog ticket.
        if (current != null || window == null) return@LaunchedEffect
        try {
            if (allowWake) {
                try {
                    page.app.enableBackgroundWake(window::get).await()
                    wake = true
                } finally { allowWake = false }
            } else {
                load()
                wake = page.app.wakeEnabled().await()
                quick = page.app.quickRepliesEnabled().await()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: AccessExpired) { allowWake = false; error = R.string.panel_denied }
        catch (_: Exception) { allowWake = false; error = R.string.panel_failed }
    }
    val who = current
    if (who != null) {
        BackHandler { current = null }
        key(who) { Conversation(phone, who) { current = null } }
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.mobile_name), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        TextButton(onClick = page::finish) { Text(stringResource(R.string.panel_close)) }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error != 0) Problem(error)
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (rows.isEmpty() && !busy && error == 0) item { Text(stringResource(R.string.panel_empty)) }
        items(rows, key = { it.id }) { row ->
            Surface(onClick = { current = row }, enabled = !busy, shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()
                    .action(if (row.reviewNeeded) PanelAction.REVIEW_NEEDED else PanelAction.CONTACT)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(row.name, Modifier.weight(1f))
                    if (row.reviewNeeded) Text(stringResource(R.string.panel_review_needed),
                        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        if (more) item { TextButton(onClick = { work { load(rows.last().id) } }) { Text(stringResource(R.string.panel_more)) } }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(name, { name = it }, enabled = !busy, singleLine = true, modifier = Modifier.weight(1f),
                    label = { Text(stringResource(R.string.panel_name)) })
                TextButton(enabled = !busy && name.isNotBlank(), onClick = { work {
                    val label = name.trim()
                    val target = phone.request("create") { put("name", label) } as org.json.JSONObject
                    check(target.getString("home") == phone.home)
                    name = ""
                    current = Contact(phone.home, target.getString("assistant"), label, null)
                } }) { Text(stringResource(R.string.panel_add)) }
            }
        }
        item {
            Setting(R.string.panel_wake, wake, !busy && !allowWake && window != null) { on ->
                error = 0
                if (!on) work { page.app.disableBackgroundWake().await(); quick = false; wake = false }
                else if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                else allowWake = true
            }
            if (wake) Setting(R.string.panel_quick, quick, !busy && window != null) { on -> work {
                page.app.enableQuickReplies(on, page.ticket()::get).await(); quick = on
            } }
            TextButton(enabled = !busy, onClick = { stopping = true }) { Text(stringResource(R.string.panel_shutdown)) }
        }
    }
    if (stopping) AlertDialog(onDismissRequest = { stopping = false }, title = { Text(stringResource(R.string.panel_shutdown_title)) },
        text = { Text(stringResource(R.string.panel_shutdown_detail)) }, confirmButton = {
            TextButton(onClick = { stopping = false; work { page.app.stop().await(); page.finish() } }) { Text(stringResource(R.string.panel_stop)) }
        }, dismissButton = { TextButton(onClick = { stopping = false }) { Text(stringResource(R.string.panel_cancel)) } })
}

@Composable private fun Setting(label: Int, on: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(on, change, enabled = enabled)
    }
}
