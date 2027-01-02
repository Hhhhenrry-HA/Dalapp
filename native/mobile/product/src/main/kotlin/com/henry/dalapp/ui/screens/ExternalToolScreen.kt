package com.henry.dalapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.navigation.Route
import kotlinx.coroutines.*
import kotlin.math.roundToInt
import kotlinx.serialization.json.*

internal val String.providerLabel: Int get() = when (this) {
    "tavily" -> R.string.ext_tavily
    "exa" -> R.string.ext_exa
    "gemini" -> R.string.ext_gemini
    "responses" -> R.string.ext_responses
    "novelai" -> R.string.ext_novel
    "comfly" -> R.string.ext_comfly
    "images" -> R.string.ext_images
    "mcp" -> R.string.ext_mcp
    else -> R.string.ext_select
}

private data class HeaderDraft(val name: String = "", val value: String = "", val saved: Boolean = false)

private class ToolForm(
    val provider: String = WireKind.Mcp.key,
    val item: WireItem? = null,
    private val seen: List<String> = emptyList(),
    private val storedKey: Boolean = false,
    headerNames: List<String> = emptyList(),
    config: WireToolFields? = null,
    val maxResults: Int = 0,
    private val channel: WireChannelSelection? = null,
) {
    val owner = item?.owner.orEmpty()
    private val savedEndpoint = when (config) {
        is WireToolFields.WebSearch -> config.endpoint
        is WireToolFields.Image -> config.endpoint
        is WireToolFields.MediaGen -> config.endpoint
        is WireToolFields.Mcp -> config.endpoint
        WireToolFields.WebFetch, null -> ""
    }
    val hasKey = storedKey
    var grants by mutableStateOf(seen.toSet())
    var name by mutableStateOf(item?.name.orEmpty())
    var endpoint by mutableStateOf(savedEndpoint)
    var token by mutableStateOf("")
    var clear by mutableStateOf(false)
    var limit by mutableStateOf((config as? WireToolFields.WebSearch)?.max_results)
    var profile by mutableStateOf((config as? WireToolFields.Image)?.profile)
    var model by mutableStateOf((config as? WireToolFields.MediaGen)?.model)
    var mapping by mutableStateOf(false)
    val waiting get() = preview.busy || mapping
    var prompt by mutableStateOf("")
    val preview = PreviewAction()
    val headers = mutableStateListOf<HeaderDraft>().apply {
        headerNames.forEach { add(HeaderDraft(it, saved = true)) }
    }
    fun address(value: String) {
        if (value != endpoint) {
            endpoint = value
            // Never carry freshly typed secrets to another address. Saved
            // references stay opaque until Rust checks the destination.
            token = ""
            headers.indices.forEach { index ->
                val header = headers[index]
                if (header.value.isNotEmpty()) headers[index] = header.copy(value = "")
            }
        }
    }

    fun edit() = WireChannelEdit(
        name, endpoint, token, clear, grants.toList(),
        max_results = limit, profile = profile, model = model,
    )

    fun drawing() = WireDrawingDraft(checkNotNull(channel), edit())

    fun mcp() = WireMcpDraft(
        previous = item?.let { WireToolStamp(it.id, it.revision, seen) }, endpoint = endpoint, token = token,
        keep_key = hasKey && !clear,
        retain_headers = headers.filter { it.saved && it.value.isEmpty() }.map { it.name },
        header_rows = headers.filterNot { it.saved && it.value.isEmpty() }.map { it.name to it.value },
    )

    companion object {
        fun channel(state: WireChannelState, current: WireChannelSummary) = ToolForm(
            current.provider, current.item, current.grant, current.has_key, emptyList(),
            current.config, current.max_results, WireChannelSelection(state.selected, state.stamp),
        )
        fun mcp(row: WireToolRow) = ToolForm(
            item = row.item, seen = row.grant, storedKey = row.has_key, headerNames = row.header_names,
            config = row.config,
        )
    }
}

internal fun WireToolRow.stamp() = WireToolStamp(item.id, item.revision, grant)

@Composable
internal fun toolStatus(status: WireToolStatus, authorized: Int): String = when (status) {
    WireToolStatus.Multiple -> stringResource(R.string.ext_multiple)
    WireToolStatus.Disabled -> stringResource(R.string.ext_disabled)
    WireToolStatus.Incomplete -> stringResource(R.string.ext_incomplete)
    WireToolStatus.Missing -> stringResource(R.string.ext_missing)
    WireToolStatus.Paused -> stringResource(R.string.ext_paused)
    WireToolStatus.Offline -> stringResource(R.string.ext_offline)
    WireToolStatus.DeviceMissing -> stringResource(R.string.ext_ssh_missing)
    WireToolStatus.Installed -> stringResource(R.string.ext_ssh_installed)
    WireToolStatus.Unassigned -> stringResource(R.string.ext_none)
    WireToolStatus.Authorized -> stringResource(R.string.ext_authorized, authorized)
}

private fun Exception.toolIssue(image: Boolean = false) = when (bindingCode()) {
    "invalid" -> R.string.ext_invalid
    "stale" -> R.string.network_edit_stale
    "denied" -> R.string.ext_key_change
    "unavailable" -> R.string.ext_unavailable
    else -> if (image) R.string.ext_check else R.string.ext_error
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExternalToolScreen(resident: AndroidResident, page: Route, inbox: Inbox, back: () -> Unit) {
    val (kind, title) = when (page) {
        Route.Mcp -> WireKind.Mcp to R.string.settings_mcp
        Route.ImageGeneration -> WireKind.Image to R.string.settings_drawing
        else -> WireKind.Web to R.string.settings_search
    }
    val isMcp = kind == WireKind.Mcp
    var install by remember { mutableStateOf<McpInstall?>(null) }
    var channels by remember(kind) { mutableStateOf<WireChannelState?>(null) }
    var rows by remember { mutableStateOf(emptyList<WireToolRow>()) }
    var form by remember(kind) { mutableStateOf<ToolForm?>(null) }
    var removing by remember { mutableStateOf<WireItem?>(null) }
    var issue by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val waiting = form?.waiting == true
    val scope = rememberCoroutineScope()
    val selected = channels?.selected.orEmpty()
    suspend fun refresh(keepDraft: Boolean = false) {
        if (isMcp) {
            rows = resident.read { tools(WireToolCommand.Inventory(kind)).jsonArray.map(WireToolRow::read) }
            form = null
        } else {
            val state = resident.read { WireChannelState.read(tools(WireToolCommand.Channels(kind))) }
            channels = state
            if (!keepDraft) form = state.current?.let { ToolForm.channel(state, it) }
        }
    }
    fun write(exit: Boolean = false, keepDraft: Boolean = false, change: PhoneHome.() -> Unit) {
        if (busy || form?.waiting == true) return
        busy = true
        issue = 0
        scope.launch {
            try {
                resident.change(change)
                if (exit) back() else refresh(keepDraft)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { issue = e.toolIssue() }
            finally { busy = false }
        }
    }
    LaunchedEffect(resident, kind) {
        try { refresh() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { issue = e.toolIssue() }
    }
    fun select(next: String, label: String = "", exit: Boolean = false) {
        val state = channels ?: return
        val change = WireChannelChange(kind, WireChannelSelection(state.selected, state.stamp), next, label, form?.edit())
        write(exit) { tools(WireToolCommand.SelectChannel(change)) }
    }
    fun save(current: ToolForm) {
        if (!isMcp) return select(selected)
        val action = WireToolCommand.SaveMcp(current.name, current.mcp(), current.grants.toList())
        write { tools(action) }
    }
    fun leave() {
        if (busy) return
        if (form == null) back()
        else if (isMcp) { issue = 0; form = null }
        else if (form?.waiting != true) select(selected, exit = true)
    }
    val devices = if (isMcp) rememberDevices(resident) else null
    if (devices != null && install != null) InstallDeviceMcp(devices, install!!, { install = null }) {
        install = null
        form = null
        issue = 0
    }
    BackHandler(form != null || busy) { leave() }
    SubPageScaffold(stringResource(title), ::leave) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding)) {
            if (busy) androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
                CircularProgressIndicator()
            }
            if (issue != 0) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(issue), Modifier.weight(1f).padding(16.dp), color = MaterialTheme.colorScheme.error)
                if (!isMcp && form != null) TextButton(onClick = back, enabled = !busy && !waiting) {
                    Text(stringResource(R.string.ext_discard))
                }
            }
            val current = form
            if (!isMcp || current != null) {
                Column(
                    Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
                    verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page),
                ) {
                    channels?.let { state ->
                        val disabled = state.status == WireToolStatus.Disabled
                        SectionCard(stringResource(if (kind == WireKind.Web) R.string.ext_search_service else R.string.ext_drawing_service),
                            if (kind == WireKind.Web) stringResource(R.string.ext_search_info) else null) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(selected = disabled, enabled = !busy && !waiting,
                                    onClick = { if (!disabled) select("") },
                                    label = { Text(stringResource(R.string.ext_disabled)) })
                                state.choices.forEach { entry ->
                                    val id = entry.key
                                    val name = entry.name.orEmpty()
                                    val label = if (name.isNotEmpty()) name else stringResource(entry.provider.providerLabel)
                                    FilterChip(selected = selected == id, enabled = !busy && !waiting,
                                        onClick = { if (selected != id) select(id, label) }, label = { Text(label) })
                                }
                            }
                            if (!disabled) Text(toolStatus(state.status, state.authorized), style = MaterialTheme.typography.bodySmall)
                        }
                        state.missing.forEach { item ->
                            SectionCard(item.name, stringResource(R.string.ext_unreadable)) {
                                TextButton(onClick = { removing = item }, enabled = !busy && !waiting) {
                                    Text(stringResource(R.string.ext_delete), color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                    if (current != null) key(current) {
                        ToolEditor(resident, kind, current, inbox, busy,
                            save = { save(current) }, remove = { removing = current.item }, install = { install = it })
                    }
                }
            } else LazyColumn(
                Modifier.fillMaxSize(), contentPadding = PaddingValues(DalappSpacing.Page),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page),
            ) {
                item {
                    SectionCard(stringResource(R.string.ext_choose)) {
                        OutlinedButton(onClick = { issue = 0; form = ToolForm() }) {
                            Text(stringResource(R.string.ext_mcp))
                        }
                    }
                }
                item { DeviceServices(checkNotNull(devices), inbox) { install = it } }
                items(rows, key = { it.item.id }) { row ->
                    val item = row.item
                    SectionCard(item.name, toolStatus(row.status, row.authorized)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically) {
                            if (row.config != null) {
                                Switch(checked = row.enabled, enabled = !busy,
                                    modifier = Modifier.semantics { contentDescription = item.name },
                                    onCheckedChange = { value ->
                                        write {
                                            tools(WireToolCommand.ToggleMcp(row.stamp(), value))
                                        }
                                    })
                                Spacer(Modifier.weight(1f))
                            }
                            TextButton(onClick = { removing = item }) { Text(stringResource(R.string.ext_delete)) }
                            TextButton(onClick = { issue = 0; form = ToolForm.mcp(row) }) {
                                Text(stringResource(R.string.ext_draft))
                            }
                        }
                    }
                }
            }
        }
    }
    removing?.let { item ->
        AlertDialog(onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.ext_remove, item.name)) },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    write(keepDraft = !isMcp && form?.item != item) {
                        tools(WireToolCommand.Remove(item.id, item.revision))
                    }
                }) { Text(stringResource(R.string.ext_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolEditor(
    resident: AndroidResident, kind: WireKind, form: ToolForm, inbox: Inbox,
    busy: Boolean, save: () -> Unit, remove: () -> Unit, install: (McpInstall) -> Unit,
) {
    val waiting = form.waiting
    val provider = form.provider
    SectionCard(stringResource(provider.providerLabel)) {
        val profile = form.profile
        val controls = if (profile != null) drawingControls(resident, profile, form.endpoint) else null
        if (kind == WireKind.Mcp) Text(stringResource(R.string.ext_mcp_enable), style = MaterialTheme.typography.bodySmall)
        PlainField(stringResource(R.string.ext_title), form.name) { form.name = it }
        PlainField(stringResource(R.string.ext_endpoint), form.endpoint) { form.address(it) }
        if (controls != null) DrawingAddress(controls)
        if (form.hasKey) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(form.clear, { form.clear = it; form.token = "" })
                Text(stringResource(R.string.ext_clear_secret))
            }
        }
        if (!form.clear) {
            SecretField(stringResource(when {
                form.hasKey -> R.string.ext_secret
                controls?.workflow == true -> R.string.ext_auth
                else -> R.string.ext_token
            }), form.token) { form.token = it }
        }
        form.limit?.let { limit ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ext_limit), Modifier.weight(1f))
                Text(limit.toString(), style = MaterialTheme.typography.labelLarge)
            }
            val maximum = form.maxResults
            Slider(value = limit.toFloat(), valueRange = 1f..maximum.toFloat(), steps = maximum - 2,
                onValueChange = { form.limit = it.roundToInt() })
        }
        if (kind == WireKind.Mcp) McpFields(resident, form, install)
        if (profile != null && controls != null) {
            val scope = rememberCoroutineScope()
            var mapFailed by remember { mutableStateOf(false) }
            if (mapFailed) Text(stringResource(R.string.draw_map_invalid), color = MaterialTheme.colorScheme.error)
            DrawingFields(resident, profile, controls, form::drawing, { role, id ->
                if (!form.mapping) {
                    form.mapping = true
                    mapFailed = false
                    scope.launch {
                        try {
                            val nodes = resident.read {
                                WireDrawingMapping.read(tools(WireToolCommand.MapNode(profile.nodes.orEmpty(), role, id))).nodes
                            }
                            val current = form.profile
                            if (current != null && current.workflow == profile.workflow && current.nodes == profile.nodes) form.profile = current.copy(nodes = nodes)
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { mapFailed = true }
                        finally { form.mapping = false }
                    }
                }
            }) { form.profile = it }
        }
        form.model?.let { model -> PlainField(stringResource(R.string.ext_model), model) { form.model = it } }
    }
    if (kind != WireKind.Web) {
        PreviewTool(resident, form, kind, inbox, waiting || busy)
    }
    SectionCard(stringResource(R.string.ext_grant), stringResource(R.string.ext_notice)) {
        inbox.friends.forEach { friend ->
            if (form.owner.isEmpty() || form.owner == friend.key) {
                val checked = friend.key in form.grants
                Row(
                    Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, enabled = !busy) { add ->
                        form.grants = if (add) form.grants + friend.key else form.grants - friend.key
                    }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(friend.name, Modifier.weight(1f))
                    Checkbox(checked, null)
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
        if (form.item != null) TextButton(onClick = remove, enabled = !busy && !waiting) {
            Text(stringResource(R.string.ext_delete), color = MaterialTheme.colorScheme.error)
        }
        Button(onClick = save, enabled = !busy && !waiting && form.name.isNotBlank()) {
            Text(stringResource(R.string.ext_save))
        }
    }
}

@Composable
private fun McpFields(resident: AndroidResident, form: ToolForm, install: (McpInstall) -> Unit) {
    var paste by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf("") }
    var options by remember { mutableStateOf(emptyList<WireMcpSource>()) }
    var issue by remember { mutableIntStateOf(0) }
    if (form.endpoint.startsWith("http://", ignoreCase = true)) {
        Text(stringResource(R.string.ext_unsafe_http), color = MaterialTheme.colorScheme.error)
    }
    TextButton(onClick = { paste = true }) { Text(stringResource(R.string.ext_paste)) }
    Text(stringResource(R.string.ext_headers), style = MaterialTheme.typography.titleSmall)
    form.headers.forEachIndexed { index, row ->
        if (row.saved) Text(row.name)
        else PlainField(stringResource(R.string.ext_header_name), row.name) {
            form.headers[index] = row.copy(name = it)
        }
        SecretField(stringResource(if (row.saved) R.string.ext_secret else R.string.ext_header_value), row.value) {
            form.headers[index] = row.copy(value = it)
        }
        TextButton(onClick = { form.headers.removeAt(index) }) { Text(stringResource(R.string.ext_remove_header)) }
    }
    TextButton(enabled = form.headers.size < 32, onClick = { form.headers.add(HeaderDraft()) }) {
        Text(stringResource(R.string.ext_add_header))
    }
    if (!paste) return
    LaunchedEffect(source, resident) {
        options = emptyList()
        issue = 0
        if (source.isBlank()) return@LaunchedEffect
        delay(200)
        try {
            options = resident.read { tools(WireToolCommand.McpSources(source)).jsonArray.map(WireMcpSource::read) }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { issue = failure.toolIssue() }
    }
    fun dismiss() { paste = false; source = ""; options = emptyList(); issue = 0 }
    AlertDialog(onDismissRequest = ::dismiss,
        title = { Text(stringResource(R.string.ext_paste)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                MultilineField(stringResource(R.string.ext_source), source) { source = it }
                if (issue != 0) Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
                options.forEach { choice ->
                    when (choice) {
                        is WireMcpSource.Issue -> {
                            if (choice.name.isNotBlank()) Text(choice.name, style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(when (choice.issue) {
                                WireSourceIssue.Website -> R.string.ext_mcp_website
                                WireSourceIssue.Mixed -> R.string.ext_mcp_mixed
                                WireSourceIssue.Environment -> R.string.ext_mcp_env
                                WireSourceIssue.Stdio -> R.string.ext_mcp_stdio
                                WireSourceIssue.Sse -> R.string.ext_mcp_sse
                                WireSourceIssue.Command -> R.string.ext_mcp_command
                                WireSourceIssue.Headers -> R.string.ext_mcp_headers_invalid
                                WireSourceIssue.Invalid -> R.string.ext_invalid
                            }))
                        }
                        is WireMcpSource.Package -> {
                            TextButton(onClick = { dismiss(); install(McpInstall(choice)) }) {
                                Text(stringResource(R.string.ext_ssh_install, choice.`package`, choice.version))
                            }
                        }
                        is WireMcpSource.Remote -> TextButton(onClick = {
                            form.address(choice.url)
                            form.name = choice.name.ifBlank { form.name }
                            form.headers.clear()
                            form.token = ""
                            form.clear = form.hasKey
                            choice.headers.forEach { (name, value) -> form.headers.add(HeaderDraft(name, value)) }
                            dismiss()
                        }) { Text(stringResource(R.string.ext_import, choice.name.ifBlank { choice.url.substringBefore('?') })) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = ::dismiss) { Text(stringResource(android.R.string.cancel)) } })
}

@Composable
private fun PreviewTool(
    resident: AndroidResident, form: ToolForm, kind: WireKind, inbox: Inbox, busy: Boolean
) {
    val scope = rememberCoroutineScope()
    val image = kind == WireKind.Image
    val label = stringResource(if (image) R.string.ext_try else R.string.ext_refresh)
    var issue by remember { mutableIntStateOf(0) }
    var tools by remember { mutableStateOf<List<WireToolInfo>?>(null) }
    val cache = LocalContext.current.cacheDir
    var drawings by remember(form) { mutableStateOf(emptyList<TrialDrawing>()) }
    DisposableEffect(drawings) {
        val batch = drawings
        onDispose { batch.forEach { it.discard() } }
    }
    if (!image) {
        val current = form.mcp()
        LaunchedEffect(current) {
            tools = null
            issue = 0
        }
    }
    SectionCard(label, if (image) stringResource(R.string.ext_paid) else null) {
        if (image) PlainField(stringResource(R.string.ext_text), form.prompt) { form.prompt = it }
        OutlinedButton(enabled = !busy && (!image || form.prompt.isNotBlank()), onClick = {
            val draft = if (image) WireToolPreview.Image(form.drawing(), form.prompt)
                else WireToolPreview.Mcp(form.mcp())
            form.preview.start(scope) {
                issue = 0
                tools = null
                try {
                    if (image) drawings = resident.trial(draft, cache)
                    else {
                        val reply = resident.previewTool(draft)
                        if (draft == WireToolPreview.Mcp(form.mcp())) tools = WireMcpDiscovery.read(reply.json()).tools
                    }
                } catch (e: CancellationException) {
                    if (image) issue = R.string.friend_trial_stopped
                    throw e
                } catch (e: Exception) { if (image || draft == WireToolPreview.Mcp(form.mcp())) issue = e.toolIssue(image) }
            }
        }) { Text(label) }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (image && form.preview.busy) TextButton(onClick = { form.preview.stop() }) {
            Text(stringResource(R.string.friend_trial_stop))
        }
        if (issue != 0) Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
        for (drawing in drawings) {
            val targets = inbox.friends.associate { friend ->
                val peers = inbox.friends.filter { it.name == friend.name }.map { it.key }
                val tag = com.henry.dalapp.feature.chat.identityMarker(friend.key, peers)
                friend.key to if (tag == null) friend.name else "${friend.name} · $tag"
            }
            DrawingWithPortrait(resident, drawing.attachment, null, targets) { drawing.file }
        }
        tools?.let { entries ->
            if (entries.isEmpty()) Text(stringResource(R.string.ext_empty))
            entries.forEach { tool ->
                Text(tool.name, style = MaterialTheme.typography.titleSmall)
                Text(tool.description, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
