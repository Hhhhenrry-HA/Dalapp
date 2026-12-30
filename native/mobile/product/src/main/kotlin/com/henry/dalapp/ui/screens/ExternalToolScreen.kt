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
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.navigation.Route
import kotlinx.coroutines.*
import kotlin.math.roundToInt
import kotlinx.serialization.json.*

private fun JsonObject.textFor(key: String) = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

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
    val row: JsonObject? = null,
    val config: JsonObject = JsonObject(emptyMap()),
    val channel: JsonObject? = null,
) {
    val item = row?.getValue("item")?.jsonObject
    val owner = item?.textFor("owner").orEmpty()
    val seen = row?.getValue("grant")?.jsonArray ?: JsonArray(emptyList())
    val profile = config["profile"]?.jsonObject
    val hasKey get() = row?.textFor("has_key") == "true" && endpoint == config.textFor("endpoint")
    var grants by mutableStateOf(seen.map { it.jsonPrimitive.content }.toSet())
    var name by mutableStateOf(item?.textFor("name").orEmpty())
    var endpoint by mutableStateOf(config.textFor("endpoint"))
    var token by mutableStateOf("")
    var clear by mutableStateOf(false)
    var limit by mutableStateOf(config.textFor("max_results"))
    var fields by mutableStateOf((profile ?: config).mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() })
    var prompt by mutableStateOf("")
    val preview = PreviewAction()
    val headers = mutableStateListOf<HeaderDraft>().apply {
        row?.get("header_names")?.jsonArray?.forEach { add(HeaderDraft(it.jsonPrimitive.content, saved = true)) }
    }
    fun address(value: String) {
        if (value != endpoint) {
            endpoint = value
            token = ""
            headers.clear()
            clear = false
        }
    }

    fun body(kind: String) = buildJsonObject {
        put("kind", kind)
        if (channel != null) {
            put("selected", channel.getValue("selected"))
            put("stamp", channel.getValue("stamp"))
            putJsonObject("edit") {
                put("name", name)
                put("endpoint", endpoint)
                put("token", token)
                put("clear", clear)
                putJsonArray("grant") { grants.forEach { add(it) } }
                if (kind == "web") put("max_results", limit.toIntOrNull())
                else putJsonObject("fields") {
                    if (profile == null) put("model", fields["model"].orEmpty())
                    else fields.forEach { (key, value) -> if (key != "engine") put(key, value) }
                }
            }
            return@buildJsonObject
        }
        put("name", name.trim())
        if (item != null) {
            put("id", item.getValue("id"))
            put("revision", item.getValue("revision"))
            put("seen", seen)
        }
        put("keep_key", hasKey && token.isEmpty() && !clear)
        putJsonArray("retain_headers") { headers.filter { it.saved && it.value.isEmpty() }.forEach { add(it.name) } }
        putJsonArray("header_rows") {
            headers.filterNot { it.saved && it.value.isEmpty() }.forEach { row ->
                addJsonObject { put("name", row.name.trim()); put("value", row.value) }
            }
        }
        put("endpoint", endpoint.trim())
        put("token", token.trim())
    }
}

@Composable
internal fun JsonObject.toolStatus(): String = when (string("status")) {
    "multiple" -> stringResource(R.string.ext_multiple)
    "disabled" -> stringResource(R.string.ext_disabled)
    "incomplete" -> stringResource(R.string.ext_incomplete)
    "missing" -> stringResource(R.string.ext_missing)
    "paused" -> stringResource(R.string.ext_paused)
    "offline" -> stringResource(R.string.ext_offline)
    "device_missing" -> stringResource(R.string.ext_ssh_missing)
    "installed" -> stringResource(R.string.ext_ssh_installed)
    "unassigned" -> stringResource(R.string.ext_none)
    "authorized" -> stringResource(R.string.ext_authorized, number("authorized").toInt())
    else -> stringResource(R.string.ext_error)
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
        Route.Mcp -> "mcp" to R.string.settings_mcp
        Route.ImageGeneration -> "image" to R.string.settings_drawing
        else -> "web" to R.string.settings_search
    }
    val isMcp = kind == "mcp"
    var install by remember { mutableStateOf<JsonObject?>(null) }
    var channels by remember(kind) { mutableStateOf<JsonObject?>(null) }
    var rows by remember { mutableStateOf(emptyList<JsonObject>()) }
    var form by remember(kind) { mutableStateOf<ToolForm?>(null) }
    var removing by remember { mutableStateOf<JsonObject?>(null) }
    var issue by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val waiting = form?.preview?.busy == true
    val scope = rememberCoroutineScope()
    val selected = channels?.textFor("selected").orEmpty()
    suspend fun refresh(keepDraft: Boolean = false) {
        if (isMcp) {
            rows = resident.read { tools("list") { put("kind", kind) }.jsonArray.map { it.jsonObject } }
            form = null
        } else {
            val state = resident.read { tools("channels") { put("kind", kind) }.jsonObject }
            channels = state
            if (!keepDraft) {
                form = (state["current"] as? JsonObject)?.let { ToolForm(it, it.getValue("config").jsonObject, state) }
            }
        }
    }
    fun write(exit: Boolean = false, keepDraft: Boolean = false, change: PhoneHome.() -> Unit) {
        if (busy || form?.preview?.busy == true) return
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
        val draft = form?.body(kind)
        write(exit) {
            tools("select_channel") {
                put("kind", kind)
                put("selected", state.getValue("selected"))
                put("stamp", state.getValue("stamp"))
                draft?.get("edit")?.let { put("edit", it) }
                put("next", next)
                put("label", label)
            }
        }
    }
    fun save(current: ToolForm) {
        if (!isMcp) return select(selected)
        val body = current.body(kind)
        val grants = current.grants
        write {
            tools("save") {
                body.forEach { (key, value) -> put(key, value) }
                if (current.owner.isNotEmpty()) put("owner", target(current.owner))
                putJsonArray("grant") { grants.forEach { add(target(it)) } }
            }
        }
    }
    fun leave() {
        if (busy) return
        if (form == null) back()
        else if (isMcp) { issue = 0; form = null }
        else if (form?.preview?.busy != true) select(selected, exit = true)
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
                        val disabled = state.string("status") == "disabled"
                        SectionCard(stringResource(if (kind == "web") R.string.ext_search_service else R.string.ext_drawing_service),
                            if (kind == "web") stringResource(R.string.ext_search_info) else null) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(selected = disabled, enabled = !busy && !waiting,
                                    onClick = { if (!disabled) select("") },
                                    label = { Text(stringResource(R.string.ext_disabled)) })
                                state.getValue("choices").jsonArray.forEach { option ->
                                    val entry = option.jsonObject
                                    val id = entry.string("key")
                                    val name = entry.textFor("name")
                                    val label = if (name.isNotEmpty()) name else stringResource(entry.string("provider").providerLabel)
                                    FilterChip(selected = selected == id, enabled = !busy && !waiting,
                                        onClick = { if (selected != id) select(id, label) }, label = { Text(label) })
                                }
                            }
                            if (!disabled) Text(state.toolStatus(), style = MaterialTheme.typography.bodySmall)
                        }
                        state.getValue("missing").jsonArray.forEach { entry ->
                            val item = entry.jsonObject
                            SectionCard(item.string("name"), stringResource(R.string.ext_unreadable)) {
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
                items(rows, key = { it.getValue("item").jsonObject.string("id") }) { row ->
                    val item = row.getValue("item").jsonObject
                    val config = row["config"] as? JsonObject
                    SectionCard(item.string("name"), row.toolStatus()) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically) {
                            if (config != null) {
                                Switch(checked = row.flag("enabled"), enabled = !busy,
                                    modifier = Modifier.semantics { contentDescription = item.string("name") },
                                    onCheckedChange = { value ->
                                        write {
                                            tools("toggle_mcp") {
                                                put("id", item.getValue("id"))
                                                put("revision", item.getValue("revision"))
                                                put("seen", row.getValue("grant"))
                                                put("enabled", value)
                                            }
                                        }
                                    })
                                Spacer(Modifier.weight(1f))
                            }
                            TextButton(onClick = { removing = item }) { Text(stringResource(R.string.ext_delete)) }
                            TextButton(onClick = { issue = 0; form = ToolForm(row, config ?: JsonObject(emptyMap())) }) {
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
            title = { Text(stringResource(R.string.ext_remove, item.string("name"))) },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    write(keepDraft = !isMcp && form?.item != item) {
                        tools("remove") {
                            put("id", item.getValue("id"))
                            put("revision", item.getValue("revision"))
                        }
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
    resident: AndroidResident, kind: String, form: ToolForm, inbox: Inbox,
    busy: Boolean, save: () -> Unit, remove: () -> Unit, install: (JsonObject) -> Unit,
) {
    val waiting = form.preview.busy
    val provider = if (kind == "mcp") kind else form.row!!.string("provider")
    SectionCard(stringResource(provider.providerLabel)) {
        val controls = if (form.profile != null) drawingControls(resident, form.fields, form.endpoint) else null
        if (kind == "mcp") Text(stringResource(R.string.ext_mcp_enable), style = MaterialTheme.typography.bodySmall)
        PlainField(stringResource(R.string.ext_title), form.name) { form.name = it }
        if (kind == "mcp" || "endpoint" in form.config) {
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
                    controls?.containsKey("workflow") == true -> R.string.ext_auth
                    else -> R.string.ext_token
                }), form.token) {
                    form.token = it
                }
            }
        }
        if ("max_results" in form.config) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ext_limit), Modifier.weight(1f))
                Text(form.limit, style = MaterialTheme.typography.labelLarge)
            }
            val maximum = checkNotNull(form.row).number("max_results").toInt()
            Slider(value = form.limit.toFloat(), valueRange = 1f..maximum.toFloat(), steps = maximum - 2,
                onValueChange = { form.limit = it.roundToInt().toString() })
        }
        if (kind == "mcp") McpFields(resident, form, install)
        if (kind == "image") {
            if (form.profile != null) {
                if (controls != null) DrawingFields(resident, form.fields, controls, { form.body(kind) }) { key, value ->
                    form.fields = form.fields + (key to value)
                }
            } else PlainField(stringResource(R.string.ext_model), form.fields["model"].orEmpty()) {
                form.fields = form.fields + ("model" to it)
            }
        }
    }
    if (kind != "web") {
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
private fun McpFields(resident: AndroidResident, form: ToolForm, install: (JsonObject) -> Unit) {
    var paste by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf("") }
    var options by remember { mutableStateOf(emptyList<JsonObject>()) }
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
            options = resident.read { tools("mcp_sources") { put("input", source) }.jsonArray.map { it.jsonObject } }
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
                    val label = choice.textFor("name").ifBlank { choice.textFor("url").substringBefore('?') }
                    val issueKey = choice.textFor("issue")
                    when {
                        issueKey.isNotEmpty() -> {
                            if (label.isNotBlank()) Text(label, style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(when (issueKey) {
                                "website" -> R.string.ext_mcp_website
                                "mixed" -> R.string.ext_mcp_mixed
                                "environment" -> R.string.ext_mcp_env
                                "stdio" -> R.string.ext_mcp_stdio
                                "sse" -> R.string.ext_mcp_sse
                                "command" -> R.string.ext_mcp_command
                                "headers" -> R.string.ext_mcp_headers_invalid
                                else -> R.string.ext_invalid
                            }))
                        }
                        "package" in choice -> {
                            TextButton(onClick = { dismiss(); install(choice) }) {
                                Text(stringResource(R.string.ext_ssh_install, choice.string("package"), choice.string("version")))
                            }
                        }
                        else -> TextButton(onClick = {
                            form.address(choice.string("url"))
                            form.name = choice.textFor("name").ifBlank { form.name }
                            form.headers.clear()
                            form.token = ""
                            form.clear = form.hasKey
                            choice.getValue("headers").jsonObject.forEach { (name, value) ->
                                form.headers.add(HeaderDraft(name, value.jsonPrimitive.content))
                            }
                            dismiss()
                        }) { Text(stringResource(R.string.ext_import, label)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = ::dismiss) { Text(stringResource(android.R.string.cancel)) } })
}

@Composable
private fun PreviewTool(
    resident: AndroidResident, form: ToolForm, kind: String, inbox: Inbox, busy: Boolean
) {
    val scope = rememberCoroutineScope()
    val image = kind == "image"
    val label = stringResource(if (image) R.string.ext_try else R.string.ext_refresh)
    var issue by remember { mutableIntStateOf(0) }
    var tools by remember { mutableStateOf<JsonArray?>(null) }
    val cache = LocalContext.current.cacheDir
    var drawings by remember(form) { mutableStateOf(emptyList<TrialDrawing>()) }
    DisposableEffect(drawings) {
        val batch = drawings
        onDispose { batch.forEach { it.discard() } }
    }
    if (!image) {
        val current = form.body(kind)
        LaunchedEffect(current) {
            tools = null
            issue = 0
        }
    }
    SectionCard(label, if (image) stringResource(R.string.ext_paid) else null) {
        if (image) PlainField(stringResource(R.string.ext_text), form.prompt) { form.prompt = it }
        OutlinedButton(enabled = !busy && (!image || form.prompt.isNotBlank()), onClick = {
            val body = form.body(kind)
            val draft = buildJsonObject {
                body.forEach { (k,v) -> put(k,v) }
                put("prompt", form.prompt)
            }
            form.preview.start(scope) {
                issue = 0
                tools = null
                try {
                    if (image) drawings = resident.trial(draft, cache)
                    else {
                        val reply = resident.previewTool(draft)
                        if (body == form.body(kind)) tools = reply.json().jsonArray
                    }
                } catch (e: CancellationException) {
                    if (image) issue = R.string.friend_trial_stopped
                    throw e
                } catch (e: Exception) { if (image || body == form.body(kind)) issue = e.toolIssue(image) }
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
                Text(tool.jsonObject.textFor("name"), style = MaterialTheme.typography.titleSmall)
                Text(tool.jsonObject.textFor("description"), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
