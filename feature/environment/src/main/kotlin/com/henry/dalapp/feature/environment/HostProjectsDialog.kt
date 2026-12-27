package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.identityMarker
import com.henry.dalapp.host.HostProject
import com.henry.dalapp.host.HostProjectActions
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Each edit carries the revision it was based on; a stale edit is rejected and the list is reread. */
@Composable
internal fun HostProjectsDialog(fleet: HostFleet, device: HostDevice, phoneAssistants: Map<String, String>, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var projects by remember { mutableStateOf<List<HostProject>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
    var path by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    val names = remember(device.assistants) {
        device.assistants.associate { assistant ->
            val same = device.assistants.filter { it.name == assistant.name }.map { it.id }
            assistant.id to (identityMarker(assistant.id, same)?.let { "${assistant.name} · $it" } ?: assistant.name)
        }
    }

    fun call(action: String, project: HostProject? = null, done: () -> Unit = {}) {
        if (busy) return
        busy = true
        notice = null
        scope.launch {
            try {
                projects = fleet.manageProjects(device, action, project)
                done()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val code = (e as? HostFailure)?.code
                notice = when (code) {
                    HostProjectActions.MISSING -> R.string.host_project_missing
                    HostProjectActions.RESERVED -> R.string.host_project_reserved
                    HostProjectActions.DUPLICATE -> R.string.host_project_duplicate
                    HostProjectActions.FULL -> R.string.host_project_full
                    // Names and paths are bounded by the fields; a refused record is about its tool locations.
                    "INVALID" -> R.string.host_project_tool_dirs_invalid
                    "STALE", "NOT_FOUND" -> R.string.host_project_stale
                    else -> R.string.host_projects_failed
                } to true
                if (code == "STALE" || code == "NOT_FOUND") {
                    projects = try { fleet.manageProjects(device, HostProjectActions.LIST) } catch (c: CancellationException) { throw c }
                        catch (_: Exception) { null }
                }
            } finally { busy = false }
        }
    }
    LaunchedEffect(device.serverId) { call(HostProjectActions.LIST) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.host_projects)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HostMessage(R.string.host_projects_scope)
                notice?.let { (text, error) ->
                    when (text) {
                        R.string.host_project_full -> HostMessage(text, HostProject.MAX_PROJECTS, error = error)
                        R.string.host_project_tool_dirs_invalid -> HostMessage(text, HostProject.MAX_TOOL_DIRS, error = error)
                        else -> HostMessage(text, error = error)
                    }
                }
                val current = projects
                if (current != null && current.isEmpty()) HostMessage(R.string.host_projects_empty)
                current?.forEach { project ->
                    HorizontalDivider()
                    Text(project.name, style = MaterialTheme.typography.titleSmall)
                    Text(project.path, style = MaterialTheme.typography.bodySmall)
                    ProjectAssistants(R.string.host_project_assistants, R.string.host_project_no_assistants, names, project.assistants.toSet(), enabled = !busy) { id, allow ->
                        val next = if (allow) project.assistants + id else project.assistants - id
                        call(HostProjectActions.SAVE, project.copy(assistants = next))
                    }
                    ProjectAssistants(R.string.host_project_phone_assistants, R.string.host_project_no_phone_assistants, phoneAssistants, project.phoneAssistants.toSet(),
                        enabled = !busy) { id, allow ->
                        // Keep grants of assistants since deleted here only until the next edit.
                        val kept = project.phoneAssistants.filter { it in phoneAssistants }
                        call(HostProjectActions.SAVE, project.copy(phoneAssistants = if (allow) kept + id else kept - id))
                    }
                    ProjectToolDirs(project, enabled = !busy) { call(HostProjectActions.SAVE, project.copy(toolDirs = it)) }
                    HostDialogButton(R.string.host_project_remove, { call(HostProjectActions.REMOVE, project) },
                        enabled = !busy, danger = true)
                }
                if (current != null && current.size < HostProject.MAX_PROJECTS) {
                    HorizontalDivider()
                    OutlinedTextField(path, { path = it.take(HostProject.MAX_PATH) }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.host_project_path)) }, singleLine = true, enabled = !busy)
                    OutlinedTextField(label, { label = it.take(HostProject.MAX_NAME) }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.host_project_name)) }, singleLine = true, enabled = !busy)
                    HostDialogButton(R.string.host_project_add, {
                        call(HostProjectActions.SAVE, HostProject(name = label.trim(), path = path.trim())) { path = ""; label = "" }
                    }, enabled = !busy && path.isNotBlank())
                }
            }
        },
        confirmButton = { HostDialogButton(R.string.host_projects_refresh, { call(HostProjectActions.LIST) }, enabled = !busy) },
        dismissButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = !busy) },
        properties = hostDialogProperties(busy),
    )
}

@Composable
private fun ProjectAssistants(title: Int, empty: Int, names: Map<String, String>, granted: Set<String>, enabled: Boolean,
                              onChange: (String, Boolean) -> Unit) {
    Text(stringResource(title), style = MaterialTheme.typography.labelMedium)
    if (names.isEmpty()) HostMessage(empty)
    names.forEach { (id, name) ->
        val checked = id in granted
        Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Checkbox) { onChange(id, it) },
            verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked, null, enabled = enabled)
            Text(name)
        }
    }
}

/** One full path per line; the host checks each folder when saved. A newer revision resets the draft. */
@Composable
private fun ProjectToolDirs(project: HostProject, enabled: Boolean, onSave: (List<String>) -> Unit) {
    var draft by remember(project.id, project.revision) { mutableStateOf(project.toolDirs.joinToString("\n")) }
    val next = draft.lines().map(String::trim).filter(String::isNotEmpty)
    Text(stringResource(R.string.host_project_tool_dirs), style = MaterialTheme.typography.labelMedium)
    HostMessage(R.string.host_project_tool_dirs_hint)
    OutlinedTextField(draft, { draft = it.take(HostProject.MAX_TOOL_DIRS * (HostProject.MAX_PATH + 1)) }, Modifier.fillMaxWidth(),
        minLines = 2, enabled = enabled)
    HostDialogButton(R.string.host_project_save, { onSave(next) }, enabled = enabled && next != project.toolDirs)
}
