package com.henry.dalapp.ui.screens

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.R
import com.henry.dalapp.network.CoreLicense
import com.henry.dalapp.network.MAX_NETWORK_INPUT_CHARS
import com.henry.dalapp.network.NETWORK_TEST_URL
import com.henry.dalapp.network.NetworkManager
import com.henry.dalapp.network.NetworkSource
import com.henry.dalapp.ui.components.DalappDialogBody
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun NetworkHomeEntry(onClick: () -> Unit) {
    val state by NetworkManager.state.collectAsStateWithLifecycle()
    val summary = if (!state.enabled) stringResource(R.string.network_follow_system)
        else state.selected?.name ?: stringResource(R.string.network_choose_node)
    LinkRow(Icons.Rounded.Language, R.string.network_title, summary, onClick)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NetworkScreen(onBack: () -> Unit) {
    val state by NetworkManager.state.collectAsStateWithLifecycle()
    val rulesUnavailable by NetworkManager.rulesUnavailable.collectAsStateWithLifecycle()
    val split = state.enabled && state.domesticDirect && !rulesUnavailable
    val scope = rememberCoroutineScope()
    val operationFailed = stringResource(R.string.network_action_failed)
    var busy by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<NetworkEditTarget?>(null) }
    var deleting by remember { mutableStateOf<NetworkSource?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    val stateError = state.error?.takeIf(String::isNotBlank)
    var stateErrorDismissed by remember(stateError) { mutableStateOf(false) }
    var latency by remember(state.enabled, state.selectedId) { mutableStateOf<Long?>(null) }
    var filter by remember(state.sources) { mutableStateOf("") }
    val visibleNodes = remember(state.nodes, filter) {
        state.nodes.filter { it.name.contains(filter.trim(), ignoreCase = true) }
    }
    val selected = state.selected
    val sourcesById = remember(state.sources) { state.sources.associateBy { it.id } }
    val duplicateNames = remember(state.nodes) { state.nodes.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys }
    val visibleError = actionError ?: stateError?.takeUnless { stateErrorDismissed }

    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        actionError = null
        latency = null
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                actionError = e.message?.takeIf(String::isNotBlank) ?: operationFailed
            } finally {
                busy = false
            }
        }
    }

    SubPageScaffold(stringResource(R.string.network_title), onBack) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).dalappPageWidth()) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (visibleError != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = DalappSpacing.Page),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) {
                    Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp)) {
                        Text(visibleError, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        TextButton(
                            onClick = {
                                if (visibleError == stateError) stateErrorDismissed = true
                                actionError = null
                            },
                            modifier = Modifier.align(Alignment.End),
                        ) { Text(stringResource(R.string.network_close), color = MaterialTheme.colorScheme.onErrorContainer) }
                    }
                }
            }
            if (!busy && visibleError == null && state.skippedNodes > 0) {
                Text(
                    stringResource(R.string.network_skipped_nodes, state.skippedNodes),
                    modifier = Modifier.padding(horizontal = DalappSpacing.Page, vertical = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f).selectableGroup(),
                contentPadding = PaddingValues(DalappSpacing.Page),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small),
            ) {
                item("switch") {
                    val switchLabel = stringResource(R.string.network_use_node)
                    PreferenceBlock {
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(switchLabel, style = MaterialTheme.typography.bodyLarge)
                                selected?.let {
                                    Text(stringResource(R.string.network_selected, it.name),
                                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                                }
                                Text(
                                    stringResource(when {
                                        selected == null && !state.enabled -> R.string.network_select_to_enable
                                        selected == null -> R.string.network_choose_node
                                        split -> R.string.network_node_split
                                        state.enabled -> R.string.network_node_manual
                                        else -> R.string.network_follow_system
                                    }),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.enabled,
                                onCheckedChange = { value -> perform { NetworkManager.enable(value) } },
                                modifier = Modifier.semantics { contentDescription = switchLabel },
                                enabled = !busy && (selected != null || state.enabled),
                            )
                        }
                    }
                }
                if (state.enabled) item("domestic_direct") {
                    val canToggle = !busy && !rulesUnavailable && selected != null
                    PreferenceBlock {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 64.dp)
                                .toggleable(value = split, enabled = canToggle, role = Role.Switch) { value ->
                                    perform { NetworkManager.setDomesticDirect(value) }
                                }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.network_domestic_direct), style = MaterialTheme.typography.bodyLarge)
                                Text(stringResource(R.string.network_domestic_detail), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(checked = split, onCheckedChange = null, enabled = canToggle)
                        }
                    }
                }
                item("route_notice") {
                    if (state.enabled && rulesUnavailable && selected != null) {
                        Text(stringResource(R.string.network_rules_unavailable), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    val dns = stringResource(if (split) R.string.network_dns_split else R.string.network_dns_proxy)
                    Text(stringResource(R.string.network_route_notice) + dns, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                item("actions") {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { adding = true }, enabled = !busy) {
                            Icon(Icons.Rounded.Add, null, Modifier.padding(end = 6.dp).size(18.dp))
                            Text(stringResource(R.string.network_add))
                        }
                        OutlinedButton(
                            onClick = { perform { latency = NetworkManager.test() } },
                            enabled = !busy && state.enabled && selected != null,
                        ) {
                            Icon(Icons.Rounded.NetworkCheck, null, Modifier.padding(end = 6.dp).size(18.dp))
                            Text(stringResource(R.string.network_test))
                        }
                    }
                }
                item("test_endpoint") {
                    Text(stringResource(R.string.network_test_endpoint, NETWORK_TEST_URL),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                latency?.let { ms ->
                    item("latency") {
                        Text(
                            stringResource(R.string.network_test_result, ms),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (state.sources.isNotEmpty()) item("sources") { NetworkHeading(stringResource(R.string.network_sources)) }
                items(state.sources, key = { "source:${it.id}" }) { source ->
                    PreferenceBlock {
                        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 12.dp)) {
                            Text(source.name, style = MaterialTheme.typography.bodyLarge)
                            Text(stringResource(if (source.subscription) R.string.network_source_subscription else R.string.network_source_import),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            ) {
                                TextButton(enabled = !busy, onClick = {
                                    val single = if (source.subscription) null else state.nodes.singleOrNull { it.sourceId == source.id }
                                    editing = NetworkEditTarget(source, single)
                                }) { Text(stringResource(R.string.network_edit)) }
                                if (source.subscription) TextButton(
                                    enabled = !busy, onClick = { perform { NetworkManager.refresh(source.id) } },
                                ) { Text(stringResource(R.string.network_refresh)) }
                                TextButton(enabled = !busy, onClick = { deleting = source }) {
                                    Text(stringResource(R.string.network_delete), color = if (busy) LocalContentColor.current else MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
                item("nodes") { NetworkHeading(stringResource(R.string.network_nodes)) }
                if (state.nodes.isEmpty()) item("empty_nodes") {
                    Text(stringResource(R.string.network_empty_nodes), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (state.nodes.size > 1) item("filter") {
                    OutlinedTextField(filter, { filter = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.network_search)) })
                    if (visibleNodes.isEmpty()) Text(stringResource(R.string.network_no_match))
                }
                items(visibleNodes, key = { "node:${it.id}" }) { node ->
                    val checked = selected?.id == node.id
                    val source = sourcesById[node.sourceId]
                    PreferenceBlock {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Row(
                                modifier = Modifier.weight(1f)
                                    .selectable(checked, enabled = !busy, role = Role.RadioButton) {
                                        if (!checked) perform { NetworkManager.select(node.id) }
                                    }
                                    .heightIn(min = 56.dp).padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = checked, onClick = null, enabled = !busy)
                                Column {
                                    Text(node.name, style = MaterialTheme.typography.bodyLarge)
                                    if (node.name in duplicateNames && source != null) {
                                        Text(source.name, style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            if (source != null) IconButton(
                                enabled = !busy, onClick = { editing = NetworkEditTarget(source, node) },
                                modifier = Modifier.padding(end = 4.dp),
                            ) {
                                Icon(Icons.Rounded.Edit, stringResource(R.string.network_edit_named, node.name), Modifier.size(19.dp))
                            }
                        }
                    }
                }
            }
            CoreLicense()
        }
    }

    if (adding) {
        NetworkAddDialog(onDismiss = { adding = false }, onAdd = NetworkManager::add)
    }
    editing?.let { target ->
        NetworkEditDialog(
            target = target,
            active = state.enabled && selected != null && target.node?.id == selected.id,
            dismiss = { editing = null },
            saved = {
                actionError = null
                if (filter.isNotEmpty() && target.node != null) filter = ""
                editing = null
            },
        )
    }
    deleting?.let { source ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.network_delete_title, source.name)) },
            text = { Text(stringResource(R.string.network_delete_message)) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    perform { NetworkManager.removeSource(source.id) }
                }) { Text(stringResource(R.string.network_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.network_cancel)) }
            },
        )
    }
}

@Composable
private fun NetworkHeading(title: String) {
    Text(
        title,
        modifier = Modifier.padding(top = 12.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NetworkAddDialog(onDismiss: () -> Unit, onAdd: suspend (String, String) -> Unit) {
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    val clipboard = LocalClipboardManager.current
    val readFailed = stringResource(R.string.network_file_failed)
    val inputTooLarge = stringResource(R.string.network_input_too_large)
    val clipboardEmpty = stringResource(R.string.network_clipboard_empty)
    val pickerMissing = stringResource(R.string.network_picker_missing)
    val addFailed = stringResource(R.string.network_action_failed)
    var name by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun run(fallback: String, showException: Boolean = false, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message?.takeIf { showException && it.isNotBlank() } ?: fallback
            } finally {
                busy = false
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run(readFailed) {
            val contents = withContext(Dispatchers.IO) {
                resolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                    val buffer = CharArray(MAX_NETWORK_INPUT_CHARS + 1)
                    var length = 0
                    while (length < buffer.size) {
                        val read = reader.read(buffer, length, buffer.size - length)
                        if (read < 0) break
                        length += read
                    }
                    buffer.concatToString(0, length)
                }
            }
            when {
                contents.isNullOrBlank() -> error = readFailed
                contents.length > MAX_NETWORK_INPUT_CHARS -> error = inputTooLarge
                else -> input = contents
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.network_add)) },
        text = {
            DalappDialogBody {
                Text(stringResource(R.string.network_input_hint), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(name, { name = it; error = null }, Modifier.fillMaxWidth(), enabled = !busy,
                    singleLine = true, label = { Text(stringResource(R.string.network_name)) })
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        if (it.length <= MAX_NETWORK_INPUT_CHARS) { input = it; error = null }
                        else error = inputTooLarge
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    minLines = 2,
                    maxLines = 5,
                    label = { Text(stringResource(R.string.network_input)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !busy, onClick = {
                        val text = clipboard.getText()?.text
                        when {
                            text.isNullOrBlank() -> error = clipboardEmpty
                            text.length > MAX_NETWORK_INPUT_CHARS -> error = inputTooLarge
                            else -> { input = text; error = null }
                        }
                    }) {
                        Icon(Icons.Rounded.ContentPaste, null, Modifier.padding(end = 6.dp).size(18.dp))
                        Text(stringResource(R.string.network_paste))
                    }
                    OutlinedButton(enabled = !busy, onClick = {
                        try {
                            picker.launch(arrayOf("*/*"))
                        } catch (_: ActivityNotFoundException) {
                            error = pickerMissing
                        }
                    }) {
                        Icon(Icons.Rounded.FolderOpen, null, Modifier.padding(end = 6.dp).size(18.dp))
                        Text(stringResource(R.string.network_import))
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let {
                    Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && input.isNotBlank() && input.length <= MAX_NETWORK_INPUT_CHARS,
                onClick = { run(addFailed, showException = true) { onAdd(name.trim(), input.trim()); onDismiss() } },
            ) { Text(stringResource(R.string.network_add_confirm)) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.network_cancel)) }
        },
    )
}
