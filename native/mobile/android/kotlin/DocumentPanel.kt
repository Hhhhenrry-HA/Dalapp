package com.henry.dalapp.mobile

import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private data class Entry(val path: String, val size: Long, val revision: Long)
private data class Contents(val writable: Boolean, val entries: List<Entry>)

@Composable internal fun ColumnScope.DocumentPanel(phone: Phone, who: Contact, back: () -> Unit) {
    val page = phone.page
    val scope = rememberCoroutineScope()
    var projectQuery by remember { mutableStateOf("") }
    var projects by remember(projectQuery) { mutableStateOf(emptyList<Project>()) }
    var project by remember { mutableStateOf<Project?>(null) }
    var title by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    var saved by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<ImportPreview?>(null) }
    var query by remember(project) { mutableStateOf("") }
    var contents by remember(project, query) { mutableStateOf<Contents?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val window = page.windowTicket
    val focused = LocalWindowInfo.current.isWindowFocused && window != null
    LaunchedEffect(window, reload, projectQuery) {
        if (selected?.window !== window) selected = null
        if (window == null) return@LaunchedEffect
        try {
            projects = (phone.request("projects", who) { put("query", projectQuery) } as JSONArray).objects().map(::Project)
            val chosen = project
            if (chosen != null && chosen !in projects) {
                project = null
                selected = null
                error = R.string.panel_file_stale
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { projects = emptyList(); project = null; selected = null; error = R.string.panel_failed }
    }
    LaunchedEffect(project, query, reload, window) {
        contents = null
        val folder = project ?: return@LaunchedEffect
        if (!page.foreground) return@LaunchedEffect
        try {
            val listing = phone.request("project_files", who) { put("project", folder.id); put("query", query) } as JSONObject
            if (folder.revision != listing.getLong("revision")) throw Rejected("stale")
            contents = Contents(listing.getBoolean("writable"), listing.getJSONArray("files").objects().map {
                Entry(it.getString("path"), it.getLong("size"), it.getLong("revision"))
            })
        } catch (e: CancellationException) { throw e }
        catch (_: Rejected) { error = R.string.panel_file_stale }
        catch (_: Exception) { error = R.string.panel_failed }
    }
    var office by remember(window) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(window, reload) {
        if (window == null) return@LaunchedEffect
        try {
            office = (phone.request("resources", who) { put("kind", "office"); put("query", "") } as JSONArray)
                .objects().filter { it.optString("owner") == who.id }.map { it.getString("id") }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { office = null; error = R.string.panel_failed }
    }
    val copy = selected
    if (copy != null && copy.window === window && copy.folder == project) {
        ConfirmCopy(who, copy, focused, cancel = { selected = null }) {
            if (selected !== copy || busy) return@ConfirmCopy
            selected = null; busy = true
            scope.launch {
                try {
                    copy.save(page)
                    saved = true; name = ""; query = copy.name
                } catch (e: CancellationException) { throw e }
                catch (e: NativeBinding.Failure) {
                    error = when (e.code) {
                        "denied", "stale", "missing" -> R.string.panel_file_stale
                        "invalid", "budget", "content", "busy" -> R.string.panel_file_not_saved
                        else -> R.string.panel_save_check
                    }
                } catch (_: AccessExpired) { error = R.string.panel_file_not_saved }
                catch (_: Exception) { error = R.string.panel_save_check }
                finally { busy = false; reload++ }
            }
        }
        return
    }
    fun choose(folder: Project, camera: Boolean) {
        if (busy || !focused || selected != null) return
        var filename = name.trim()
        error = 0; saved = false
        if (camera) {
            if ('.' !in filename) filename += ".jpg"
            else if (!filename.endsWith(".jpg", true) && !filename.endsWith(".jpeg", true)) {
                error = R.string.panel_camera_name
                return
            }
        }
        busy = true
        scope.launch {
            try {
                val result = phone.selectFile(who, folder, filename, camera) ?: return@launch
                if (project != folder || page.ticket() !== result.window) throw Rejected("stale")
                selected = result
            } catch (e: CancellationException) { throw e }
            catch (e: Rejected) {
                error = if (e.code == "invalid") R.string.panel_file_invalid else R.string.panel_file_stale
            } catch (_: ActivityNotFoundException) {
                error = if (camera) R.string.panel_camera_missing else R.string.panel_file_denied
            } catch (_: Exception) {
                error = if (camera) R.string.panel_camera_failed else R.string.panel_file_denied
            } finally { busy = false }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = back) { Text(stringResource(R.string.panel_back)) }
        Text(stringResource(R.string.panel_work), style = MaterialTheme.typography.titleLarge)
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.panel_choose_project))
        OutlinedTextField(projectQuery, {
            projectQuery = it; project = null; saved = false; error = 0
        }, Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
            label = { Text(stringResource(R.string.panel_project_search)) })
        if (projects.size >= 32) Text(stringResource(R.string.panel_project_limit))
        projects.forEach { entry ->
            FilterChip(selected = project == entry, onClick = { project = entry; saved = false; error = 0 }, enabled = !busy,
                modifier = Modifier.action(PanelAction.PROJECT), label = { Text(entry.name) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(title, { title = it }, Modifier.weight(1f), enabled = !busy, singleLine = true,
                label = { Text(stringResource(R.string.panel_project_name)) })
            TextButton(enabled = title.isNotBlank() && !busy, onClick = {
                busy = true; error = 0; saved = false
                scope.launch {
                    try {
                        val item = phone.request("project", who) { put("name", title.trim()) } as JSONObject
                        val added = Project(item)
                        projectQuery = added.name; project = added; title = ""; reload++
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { error = R.string.panel_failed }
                    finally { busy = false }
                }
            }) { Text(stringResource(R.string.panel_add_project)) }
        }
        val destination = project
        val listing = contents
        if (destination != null && listing?.writable == true) {
            OutlinedTextField(name, { name = it; saved = false; error = 0 }, Modifier.fillMaxWidth().action(PanelAction.FILE_NAME),
                enabled = !busy, singleLine = true, label = { Text(stringResource(R.string.panel_document_name)) })
            val ready = !busy && focused && name.isNotBlank()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = ready, onClick = { choose(destination, false) }) { Text(stringResource(R.string.panel_pick)) }
                OutlinedButton(modifier = Modifier.action(PanelAction.CAMERA), enabled = ready,
                    onClick = { choose(destination, true) }) { Text(stringResource(R.string.panel_camera)) }
            }
        }
        office?.let { active ->
            TextButton(enabled = focused && !busy, onClick = {
                busy = true; error = 0
                scope.launch {
                    try {
                        if (active.isEmpty()) phone.request("enable_office", who) {
                            put("name", page.getString(R.string.office_name))
                        } else for (id in active) phone.request("revoke_resource", who) { put("id", id) }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { error = R.string.panel_failed }
                    finally { busy = false; reload++ }
                }
            }) { Text(stringResource(if (active.isEmpty()) R.string.office_enable else R.string.office_disable)) }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error != 0) Problem(error)
        if (saved) Text(stringResource(R.string.panel_saved))
        if (destination != null) {
            if (listing?.writable == false) Text(stringResource(R.string.panel_read_only))
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), enabled = !busy,
                singleLine = true, label = { Text(stringResource(R.string.panel_search_files)) })
            TextButton(enabled = !busy, onClick = { saved = false; error = 0; reload++ }) {
                Text(stringResource(R.string.panel_file_reload))
            }
            if (listing != null) {
                if (listing.entries.isEmpty()) Text(stringResource(R.string.panel_no_files))
                listing.entries.forEach { entry ->
                    Column {
                        Text(entry.path)
                        Text(stringResource(R.string.panel_file_summary, entry.revision, entry.size),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (listing.entries.size == 128) Text(stringResource(R.string.panel_files_limit))
            }
        }
    }
}

@Composable private fun ColumnScope.ConfirmCopy(who: Contact, copy: ImportPreview, focused: Boolean,
    cancel: () -> Unit, save: () -> Unit) {
    BackHandler(onBack = cancel)
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.panel_file_confirm, who.name), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(if (copy.folder.shared) R.string.panel_review_shared else R.string.panel_review_private, copy.folder.name))
        Text(copy.name, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.panel_file_size, copy.size))
        if (copy.photo != null) {
            Image(copy.photo, stringResource(R.string.panel_camera_preview),
                Modifier.fillMaxWidth().heightIn(max = 320.dp).action(PanelAction.PHOTO_PREVIEW))
            Text(stringResource(R.string.panel_camera_metadata))
        } else Text(stringResource(R.string.panel_file_original))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(modifier = Modifier.action(PanelAction.DISCARD_COPY), onClick = cancel) { Text(stringResource(R.string.panel_cancel)) }
        Button(modifier = Modifier.action(PanelAction.SAVE_COPY), enabled = focused, onClick = save) { Text(stringResource(R.string.panel_save)) }
    }
}
