package com.henry.dalapp.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal enum class ServiceProtocol(val wire: String, val label: Int) {
    CHAT("chat_completions", R.string.protocol_chat),
    RESPONSES("responses", R.string.protocol_responses),
    MESSAGES("messages", R.string.protocol_messages),
    GOOGLE("generate_content", R.string.protocol_google)
}

// Only the current editor owns the entered connection. The chat and the model
// picker receive names and availability, never credentials.
internal class ServiceDraft(val original: ServiceRow? = null) {
    private var saved: JSONObject? = null
    private var originals = emptyMap<String, JSONObject>()
    var keepKey by mutableStateOf(false)
    val hadKey get() = saved?.optBoolean("has_key") == true
    val sameRoute get() = saved?.let {
        it.getString("address") == address.trim() && it.getString("protocol") == protocol.wire &&
            (if (it.isNull("proxy")) "" else it.getString("proxy")) == proxy.trim() &&
            (it.optString("auth") == "bearer") == bearer
    } == true
    val reuse get() = if (keepKey && sameRoute) requireNotNull(original).revision else 0L
    val canSave get() = !keepKey || sameRoute
    val varied get() = originals.values.map {
        listOf("window", "reserve", "tools", "vision", "reasoning").map(it::get)
    }.distinct().size > 1
    var replaceOptions by mutableStateOf(false)

    private suspend fun definition(phone: Phone) =
        phone.request("service_definition") { put("service", name.trim()) } as JSONObject

    suspend fun load(phone: Phone) {
        val row = requireNotNull(original)
        val ticket = phone.page.ticket()
        name = row.name
        val view = definition(phone)
        if (view.getLong("revision") != row.revision || view.isNull("definition")) throw Rejected("stale")
        originals = view.getJSONObject("definition").getJSONArray("models").objects().associateBy { it.getString("name") }
        names = originals.keys.joinToString("\n")
        val first = originals.values.first()
        window = first.getInt("window").toString()
        reserve = first.getInt("reserve").toString()
        tools = first.getBoolean("tools")
        vision = first.getBoolean("vision")
        reasoning = first.getBoolean("reasoning")
        saved = phone.page.app.connectionForPanel(name, row.revision, ticket::get).await()
        if (!phone.page.focused(ticket)) throw AccessExpired()
        saved?.let { connection ->
            protocol = ServiceProtocol.entries.single { it.wire == connection.getString("protocol") }
            address = connection.getString("address")
            proxy = if (connection.isNull("proxy")) "" else connection.getString("proxy")
            bearer = connection.optString("auth") == "bearer"
            keepKey = hadKey
        }
    }
    var name by mutableStateOf("")
    var address by mutableStateOf("")
    var protocol by mutableStateOf(ServiceProtocol.CHAT)
    var credential by mutableStateOf("")
    var proxy by mutableStateOf("")
    var bearer by mutableStateOf(false)
    var tools by mutableStateOf(true)
    var reasoning by mutableStateOf(false)
    var vision by mutableStateOf(false)
    var names by mutableStateOf("")
    var window by mutableStateOf("65536")
    var reserve by mutableStateOf("4096")
    val models get() = names.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()

    private fun connection() = JSONObject().put("service", name.trim()).put("revision", original?.revision ?: 1L)
        .put("protocol", protocol.wire).put("address", address.trim()).put("credential", if (keepKey) "" else credential)
        .put("auth", if (bearer) "bearer" else "native").put("proxy", proxy.trim().takeIf { it.isNotEmpty() })

    suspend fun discover(phone: Phone): List<String> {
        val ticket = phone.page.ticket()
        if (!phone.page.focused(ticket)) throw AccessExpired()
        val found = phone.page.app.discoverModels(connection().toString().toByteArray(), reuse, ticket::get).await()
        if (!phone.page.focused(ticket)) throw AccessExpired()
        return List(found.length(), found::getString)
    }

    suspend fun save(phone: Phone) {
        val ticket = phone.page.ticket()
        if (!phone.page.focused(ticket)) throw AccessExpired()
        check(canSave)
        val rev = if (original == null) {
            val view = definition(phone)
            if (!view.isNull("definition")) throw Rejected("stale")
            view.getLong("revision")
        } else original.revision
        val presets = JSONArray()
        val keepDifferent = varied && !replaceOptions
        for (model in models) {
            val previous = originals[model]
            val preset = previous?.let { JSONObject(it.toString()) } ?: JSONObject().put("name", model)
            if (previous == null || !keepDifferent) {
                preset.put("window", window.toInt()).put("reserve", reserve.toInt())
                    .put("tools", tools).put("vision", vision).put("reasoning", reasoning)
                if (!reasoning && previous?.optBoolean("reasoning") == true) preset.remove("reasoning_effort")
            }
            presets.put(preset)
        }
        val setting = connection().put("home", phone.home).put("revision", Math.addExact(rev, 1L)).put("models", presets)
        phone.page.app.saveFromPanel(setting.toString().toByteArray(), reuse, ticket::get).await()
        if (!phone.page.focused(ticket)) throw AccessExpired()
    }
}

internal data class ServiceRow(val name: String, val revision: Long, val problem: Int?)

internal fun JSONObject.serviceRows(): List<ServiceRow> {
    val rows = getJSONArray("available").objects().associate {
        it.getString("id") to ServiceRow(it.getString("id"), it.getLong("revision"), null)
    }.toMutableMap()
    for (fault in getJSONArray("faults").objects()) {
        val name = fault.getString("service")
        val reason = when (fault.getString("fault")) {
            "no_transport" -> R.string.service_offline
            "unreachable" -> R.string.service_unavailable
            "unconfigured" -> R.string.service_unconfigured
            else -> R.string.service_invalid
        }
        rows[name] = ServiceRow(name, fault.getLong("revision"), reason)
    }
    return rows.values.toList()
}

@Composable private fun Choice(label: Int, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, onValueChange = change)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable internal fun ColumnScope.ServicePanel(phone: Phone, who: Contact, rows: List<ServiceRow>,
    back: () -> Unit) {
    val ticket = phone.page.windowTicket
    var draft by remember(ticket) { mutableStateOf(ServiceDraft()) }
    val scope = rememberCoroutineScope()
    var searching by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    DisposableEffect(ticket) { onDispose { searching?.cancel() } }
    var add by remember(ticket) { mutableStateOf(rows.isEmpty()) }
    var deleting by remember(ticket) { mutableStateOf<ServiceRow?>(null) }
    var protocols by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    var found by remember(draft, draft.address, draft.protocol, draft.credential, draft.bearer, draft.proxy, draft.keepKey) {
        mutableStateOf(emptyList<String>())
    }
    val usable = !busy && ticket != null && LocalWindowInfo.current.isWindowFocused
    fun perform(discovery: Boolean = false, work: suspend () -> Unit) {
        if (busy || ticket == null || !phone.page.focused(ticket)) return
        busy = true
        error = 0
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { work() }
            catch (e: CancellationException) { throw e }
            catch (e: NativeBinding.Failure) {
                error = when (e.code) {
                    "missing" -> R.string.service_offline
                    "denied" -> R.string.service_invalid
                    "invalid" -> R.string.service_check_fields
                    "retryable", "unconfirmed" -> R.string.service_unavailable
                    "stale" -> R.string.service_changed
                    else -> R.string.service_failure
                }
            }
            catch (_: Rejected) { error = R.string.service_changed }
            catch (_: NumberFormatException) { error = R.string.service_check_fields }
            catch (_: Exception) { error = R.string.service_failure }
            finally { busy = false; searching = null }
        }
        if (discovery) searching = job
        job.start()
    }
    fun leave() {
        searching?.let { it.cancel(); return }
        if (busy) return
        when {
            deleting != null -> deleting = null
            add && rows.isNotEmpty() -> { draft = ServiceDraft(); add = false; error = 0; advanced = false }
            else -> back()
        }
    }
    BackHandler { leave() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = !busy || searching != null, onClick = ::leave) {
            Text(stringResource(if (searching != null) R.string.panel_cancel else R.string.panel_back))
        }
        Text(stringResource(if (!add) R.string.service_title else if (draft.original == null) R.string.service_add else R.string.service_edit),
            style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error != 0) Problem(error)
    if (!add) {
        LazyColumn(Modifier.weight(1f)) {
            items(rows, key = { it.name }) { row ->
                ListItem(
                    supportingContent = { Text(stringResource(row.problem ?: R.string.service_ready)) },
                    trailingContent = {
                        Row {
                            TextButton(enabled = usable, onClick = { perform {
                                deleting = null
                                draft = ServiceDraft(row).apply { load(phone) }
                                add = true
                            } }) { Text(stringResource(R.string.service_edit)) }
                            TextButton(enabled = usable, onClick = { deleting = row }) {
                                Text(stringResource(R.string.service_remove))
                            }
                        }
                    }) { Text(row.name) }
                if (deleting == row) {
                    Text(stringResource(R.string.service_confirm_remove, row.name))
                    Row {
                        TextButton(enabled = usable, onClick = { deleting = null }) { Text(stringResource(R.string.panel_cancel)) }
                        Button(enabled = usable, onClick = { perform {
                            phone.page.app.retireFromPanel(phone.home, row.name, row.revision, phone.page.ticket()::get).await()
                            back()
                        } }) { Text(stringResource(R.string.service_remove)) }
                    }
                }
            }
        }
        Button(modifier = Modifier.fillMaxWidth(), enabled = usable, onClick = { deleting = null; add = true }) {
            Text(stringResource(R.string.service_add))
        }
        return
    }
    val names = draft.models
    val unique = draft.original != null || rows.none { it.name == draft.name.trim() }
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            OutlinedTextField(draft.name, { draft.name = it }, Modifier.fillMaxWidth().action(PanelAction.SERVICE_NAME),
                enabled = !busy, readOnly = draft.original != null, singleLine = true, isError = !unique, label = { Text(stringResource(R.string.service_name)) })
            if (!unique) Problem(R.string.service_duplicate)
        }
        item {
            Box {
                OutlinedButton(onClick = { protocols = true }, enabled = usable) {
                    Text(stringResource(draft.protocol.label))
                }
                DropdownMenu(protocols, onDismissRequest = { protocols = false }) {
                    ServiceProtocol.entries.forEach { protocol ->
                        DropdownMenuItem(text = { Text(stringResource(protocol.label)) }, onClick = {
                            draft.protocol = protocol; protocols = false
                        })
                    }
                }
            }
        }
        item { OutlinedTextField(draft.address, { draft.address = it },
            Modifier.fillMaxWidth().action(PanelAction.SERVICE_ADDRESS), enabled = !busy, singleLine = true,
            label = { Text(stringResource(R.string.service_address)) }) }
        if (draft.hadKey) item {
            Choice(R.string.service_keep_key, draft.keepKey, usable) { draft.keepKey = it }
            if (!draft.canSave) Problem(R.string.service_new_key)
        }
        if (!draft.keepKey) item { OutlinedTextField(draft.credential, { draft.credential = it }, Modifier.fillMaxWidth(),
            enabled = !busy, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            label = { Text(stringResource(R.string.service_key)) }) }
        item {
            TextButton(enabled = usable, onClick = { advanced = !advanced }) {
                Text(stringResource(if (advanced) R.string.service_hide else R.string.service_advanced))
            }
            if (draft.varied) Choice(R.string.service_apply_all, draft.replaceOptions, usable) { draft.replaceOptions = it }
            if (draft.varied && !draft.replaceOptions) Text(stringResource(R.string.service_new_defaults))
            if (advanced) {
                OutlinedTextField(draft.proxy, { draft.proxy = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    singleLine = true, label = { Text(stringResource(R.string.service_proxy)) })
                Choice(R.string.service_bearer, draft.bearer, usable) { draft.bearer = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(draft.window, { draft.window = it }, Modifier.weight(1f), singleLine = true,
                        enabled = !busy, label = { Text(stringResource(R.string.service_window)) })
                    OutlinedTextField(draft.reserve, { draft.reserve = it }, Modifier.weight(1f), singleLine = true,
                        enabled = !busy, label = { Text(stringResource(R.string.service_reserve)) })
                }
            }
        }
        item {
            OutlinedTextField(draft.names, { draft.names = it }, Modifier.fillMaxWidth().action(PanelAction.SERVICE_MODELS),
                enabled = !busy, maxLines = 5, label = { Text(stringResource(R.string.service_models)) })
            TextButton(modifier = Modifier.action(PanelAction.DISCOVER_MODELS),
                enabled = usable && draft.canSave && draft.name.isNotBlank(), onClick = { perform(discovery = true) {
                    found = draft.discover(phone)
                    if (found.isEmpty()) error = R.string.service_no_models
                } }) { Text(stringResource(R.string.service_discover)) }
        }
        items(found) { model ->
            Row(Modifier.fillMaxWidth().toggleable(model in names, usable, Role.Checkbox) { checked ->
                draft.names = (if (checked) names + model else names - model).joinToString("\n")
            }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(model in names, null, enabled = usable)
                Text(model, Modifier.padding(start = 12.dp))
            }
        }
        item {
            Choice(R.string.service_tools, draft.tools, usable) { draft.tools = it }
            Choice(R.string.service_vision, draft.vision, usable) { draft.vision = it }
            Choice(R.string.service_reasoning, draft.reasoning, usable) { draft.reasoning = it }
        }
    }
    Button(modifier = Modifier.fillMaxWidth().action(PanelAction.SAVE_SERVICE),
        enabled = usable && unique && draft.canSave && draft.name.isNotBlank() && names.isNotEmpty(),
        onClick = { perform { draft.save(phone); back() } }) {
        Text(stringResource(R.string.service_save, who.name))
    }
}
