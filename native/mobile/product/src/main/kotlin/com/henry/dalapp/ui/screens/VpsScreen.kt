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
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import kotlinx.coroutines.*

internal fun JsonObject.on(key: String) = get(key) == JsonPrimitive(true)
internal fun JsonObject.obj(key: String) = getValue(key).jsonObject
internal fun JsonObject.rows(key: String) = getValue(key).jsonArray.map { it.jsonObject }
internal fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

internal class VpsPage(
    val title: Int,
    val load: suspend Vps.() -> JsonElement,
    val fullScreen: Boolean = false,
    val content: @Composable Vps.(JsonElement) -> Unit,
)
internal class VpsConfirmation(val label: Int, val reason: Int, val subject: String, val action: () -> Unit)

internal class Vps(
    private val devices: DeviceList,
    private val account: JsonObject?,
    private val scope: CoroutineScope,
    first: VpsPage? = null,
    private val interactive: Boolean = true,
) {
    val windows = account?.on("windows") == true
    val remoteLabel get() = if (windows) R.string.pc_name else R.string.peer_server
    val id = account?.string("id").orEmpty()
    val label = if (windows) id.takeLast(8) else id
    private val pages = mutableStateListOf(
        first ?: VpsPage(R.string.vps_manage, { inspectHost() }) { Overview(it.jsonObject) }
    )
    private var seen: JsonObject? = null
    private var phoneActions: Boolean? = null
    val page get() = pages.last()
    val root get() = pages.size == 1
    var result by mutableStateOf<JsonElement?>(null)
        private set
    var prompt by mutableStateOf<VpsConfirmation?>(null)
    var issue by mutableIntStateOf(0)
        private set
    var busy by mutableStateOf(false)
        private set
    private var uncertain by mutableStateOf(false)
    val ready get() = !busy && !uncertain
    private var job: Job? = null

    suspend fun call(method: String, data: JsonObject = buildJsonObject {}, destination: JsonObject? = account): JsonElement {
        val reply = devices.connect("vps", buildJsonObject {
            put("account", destination?.string("id").orEmpty())
            if (destination?.on("windows") == true || method == "pc_preview" || method == "pc_pair") put("windows", true)
            destination?.let { put("pin", it.string("pin")) }
            put("method", method)
            seen?.let { put("seen", it) }
            put("data", data)
        }, interactive) ?: throw HomeFailure("permission")
        when (val status = reply.string("status")) {
            "ok" -> return reply.getValue("value")
            "error" -> throw HomeFailure(reply.string("code"))
            else -> throw HomeFailure(status)
        }
    }

    suspend fun inspectHost() = call("inspect").jsonObject.also {
        if (seen != it) phoneActions = null
        seen = it
    }

    // 38/39 do not understand the newer phone actions. Check the running host,
    // not the version packed into the phone. Never probe with a real mutation.
    suspend fun hasPhoneActions(): Boolean {
        phoneActions?.let { return it }
        val view = checkNotNull(seen)
        val status = try {
            intent("phone_actions").jsonObject
        } catch (failure: HomeFailure) {
            if (failure.code in setOf("invalid", "unsupported")) {
                phoneActions = false
                return false
            }
            throw failure
        }
        if (status.getValue("home") != view.getValue("home")) throw HomeFailure("AUTH")
        phoneActions = true
        return true
    }

    suspend fun requirePhoneActions() {
        if (!hasPhoneActions()) throw HomeFailure("PHONE_ACTIONS")
    }

    suspend fun intent(action: String, fields: JsonObjectBuilder.() -> Unit = {}) =
        call("request", buildJsonObject { put("action", action); fields() })

    fun launch(action: suspend Vps.() -> Unit) {
        if (busy) return
        busy = true
        issue = 0
        job = scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                val code = failure.bindingCode()
                issue = connectionIssue(code)
                if (issue == R.string.vps_unknown || issue == R.string.vps_changed ||
                    issue == R.string.vps_check_edit || issue == R.string.vps_auth || issue == R.string.pc_auth ||
                    code == "SPACE_SAVED") uncertain = true
            } finally { if (isActive) busy = false }
        }
    }

    private suspend fun read() {
        result = page.load(this)
        uncertain = false
    }

    fun refresh() = launch {
        if (uncertain && !root) {
            // Redisplaying a draft cannot confirm a lost write.
            while (!root) pages.removeAt(pages.lastIndex)
            result = null
        }
        read()
    }

    fun open(title: Int, load: suspend Vps.() -> JsonElement, fullScreen: Boolean = false, render: @Composable Vps.(JsonElement) -> Unit) {
        if (!ready) return
        pages.add(VpsPage(title, load, fullScreen, render))
        result = null
        refresh()
    }

    fun back(entry: VpsPage, exit: () -> Unit) {
        job?.cancel()
        busy = false
        if (root || page === entry) return exit()
        backToParent()
    }

    fun backToParent() {
        if (busy || root) return
        pages.removeAt(pages.lastIndex)
        result = null
        refresh()
    }

    fun confirm(label: Int, why: Int, subject: String = this.label, action: () -> Unit) {
        if (ready) prompt = VpsConfirmation(label, why, subject, action)
    }

    fun change(up: Boolean = false, action: suspend Vps.() -> Unit) {
        if (!ready) return
        launch {
            action()
            if (up && !root) pages.removeAt(pages.lastIndex)
            result = null
            read()
        }
    }
}

internal fun Vps.connectionIssue(code: String?) = when {
    windows && code == "PHONE_ACTIONS" -> R.string.remote_upgrade_computer
    windows && code == "AUTH" -> R.string.pc_auth
    windows && code == "CHECK_EDIT" -> R.string.vps_unknown
    windows && code in setOf("unsupported", "unavailable") -> R.string.pc_runtime
    else -> vpsIssue(code)
}

internal fun vpsIssue(code: String?) = when (code) {
    "PHONE_ACTIONS" -> R.string.remote_upgrade_server
    "PC_OFFLINE" -> R.string.pc_offline
    "PC_IDENTITY" -> R.string.pc_identity
    "RELAYED" -> R.string.pc_relay_home
    "RELAY_PORT" -> R.string.pc_relay_port
    "RELAY_IN_USE" -> R.string.pc_relay_in_use
    "RELAY_DOWN" -> R.string.pc_relay_down
    "PC_QR" -> R.string.pc_rescan
    "PC_EXPIRED" -> R.string.pc_expired
    "WEB_EXPIRED" -> R.string.web_expired
    "WEB_SITE" -> R.string.web_invalid_site
    "WEB_WRONG_SITE" -> R.string.web_wrong_site
    "EXPIRED" -> R.string.peer_expired
    "MEMBER", "MEMBER_KEYS", "MEMBER_LIMIT" -> R.string.peer_key_problem
    "MEMBER_REVOKED" -> R.string.peer_revoked
    "RECEIPT" -> R.string.peer_receipt_issue
    "ROSTER" -> R.string.peer_roster_changed
    "ROOM_PENDING" -> R.string.remote_members_waiting
    "ROOM_MODEL" -> R.string.remote_members_model
    "SPACE_SAVED" -> R.string.remote_space_saved
    "PAIRED" -> R.string.peer_taken
    "CONFIG_CHANGED" -> R.string.peer_external_change
    "CHANGED", "stale", "missing", "PENDING_SWITCH" -> R.string.vps_changed
    "AUTH", "denied" -> R.string.vps_auth
    "INACTIVE", "UNCLEAN_EXIT", "ACTIVE", "BOOT" -> R.string.vps_inactive
    "OLD_WRITER" -> R.string.vps_old_service
    "OLD_IDENTITY" -> R.string.vps_old_identity
    "SQLITE" -> R.string.vps_sqlite
    "IDENTITY", "FOREIGN_UNIT", "EXISTING_HOME" -> R.string.vps_identity
    "PACKAGE", "ARTIFACT_MISMATCH", "MANIFEST_PIN" -> R.string.vps_package
    "USER" -> R.string.vps_user
    "SERVICE_ACCOUNT" -> R.string.vps_service_account
    "HOST" -> R.string.vps_host_failed
    "LOCAL_GROUP_WRITE" -> R.string.vps_local_group_write
    "ACCOUNT_PATH", "DIR" -> R.string.vps_account_path
    "PRIVATE_DIR", "PRIVATE_FILE" -> R.string.vps_private_data
    "PLATFORM" -> R.string.vps_platform
    "LINGER", "LINGER_UNKNOWN" -> R.string.vps_linger
    "BUSY", "busy" -> R.string.vps_busy
    "UPLOAD" -> R.string.vps_upload
    "CHECK_EDIT" -> R.string.vps_check_edit
    "permission" -> R.string.vps_permission
    "content" -> R.string.remote_files_text
    "conflict" -> R.string.vps_conflict
    "budget" -> R.string.vps_large
    "invalid", "format" -> R.string.ext_invalid
    "unsupported", "unavailable", "EXEC", "MANAGER_REPLY" -> R.string.vps_runtime
    "connection", "login", "changed", "key" -> deviceMessage(code)
    else -> R.string.vps_unknown
}

@Composable
internal fun VpsScreen(devices: DeviceList, account: JsonObject, exit: () -> Unit) {
    val scope = rememberCoroutineScope()
    val ui = remember(account) { Vps(devices, account, scope) }
    VpsPages(ui, exit)
}

@Composable
internal fun VpsPages(ui: Vps, exit: () -> Unit) {
    val entry = remember(ui) { ui.page }
    val back = { ui.back(entry, exit) }
    BackHandler(onBack = back)
    LaunchedEffect(ui) { if (ui.root) ui.refresh() }
    if (ui.page.fullScreen && ui.result != null) {
        key(ui.page) { ui.page.content(ui, checkNotNull(ui.result)) }
        return
    }
    if (ui.windows && ui.root && ui.issue == R.string.pc_offline) with(ui) { Reconnect() }
    SubPageScaffold(stringResource(ui.page.title), back, actions = {
        IconButton(enabled = !ui.busy, onClick = ui::refresh) {
            Icon(Icons.Rounded.Refresh, stringResource(R.string.remote_files_refresh))
        }
    }) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding()) {
            if (ui.id.isNotEmpty()) Text(if (ui.windows) stringResource(R.string.pc_title, ui.label) else ui.id, Modifier.padding(horizontal = DalappSpacing.Page),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            if (ui.issue != 0) {
                Column(Modifier.padding(horizontal = DalappSpacing.Page)) {
                    Text(stringResource(ui.issue), color = MaterialTheme.colorScheme.error)
                    if (ui.issue == R.string.vps_local_group_write && ui.id.isNotEmpty() && !ui.windows && ui.root) {
                        with(ui) { Control(R.string.vps_protect, "protect-local", R.string.vps_protect_note) }
                    }
                    TextButton(onClick = ui::refresh) {
                        Text(stringResource(if (!ui.ready && !ui.root) R.string.vps_recheck_home else R.string.vps_recheck))
                    }
                }
            }
            key(ui.page) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
                    verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
                    ui.result?.let { ui.page.content(ui, it) }
                }
            }
        }
    }
    ui.prompt?.let { ask ->
        AlertDialog(onDismissRequest = { ui.prompt = null },
            title = { Text(stringResource(ask.label)) },
            text = { DalappDialogBody { Text(ask.subject); Text(stringResource(ask.reason)) } },
            confirmButton = { TextButton(onClick = { ui.prompt = null; ask.action() }) {
                Text(stringResource(ask.label))
            } },
            dismissButton = { TextButton(onClick = { ui.prompt = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

@Composable
internal fun Vps.Action(label: Int, enabled: Boolean = true, click: () -> Unit) {
    FilledTonalButton(onClick = click, enabled = ready && enabled) { Text(stringResource(label)) }
}

@Composable
internal fun Vps.Menu(label: Int, click: () -> Unit) {
    OutlinedButton(onClick = click, enabled = ready, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(label))
    }
}

@Composable
private fun Vps.Control(label: Int, method: String, reason: Int = 0) {
    Action(label) {
        val apply = { change { call(method) } }
        if (reason == 0) apply() else confirm(label, reason, action = apply)
    }
}

@Composable
private fun Vps.Overview(state: JsonObject) {
    val installed = state.text("slot").isNotEmpty()
    val known = state.text("home").isNotEmpty()
    val allowed = state.on("authorized")
    val pending = state.on("pending")
    val legacy = state.text("legacy").isNotEmpty()
    val active = state.on("active")
    val status = when {
        known && !allowed -> R.string.vps_locked
        pending -> R.string.vps_pending
        legacy -> R.string.vps_legacy
        !installed -> if (known) R.string.vps_retained else R.string.vps_new
        state.on("failed") -> R.string.vps_failed
        active -> R.string.vps_running
        else -> R.string.vps_stopped
    }
    SectionCard(stringResource(status), if (legacy) "" else state.string("arch").uppercase()) {
        when {
            known && !allowed -> {
                val replace = state.on("linked")
                Text(stringResource(if (replace) R.string.vps_transfer_info else R.string.vps_authorize_info))
                Control(if (replace) R.string.vps_transfer else R.string.vps_authorize, "authorize",
                    if (replace) R.string.vps_transfer_info else R.string.vps_authorize_info)
            }
            pending -> {
                Text(stringResource(R.string.vps_pending_info))
                Control(R.string.vps_continue, "resume", R.string.vps_switch_info)
                if (state.on("rollback")) Control(R.string.vps_rollback, "rollback", R.string.vps_rollback_info)
            }
            !installed -> {
                val info = if (legacy) R.string.vps_recover_info else R.string.vps_install_info
                val names = (state["people"] as? JsonArray)?.joinToString("、") { it.jsonPrimitive.content }
                if (!names.isNullOrBlank()) Text(names, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(info))
                val setup = when {
                    state.on("protect") -> R.string.vps_recover_protect
                    state.on("isolated") -> R.string.vps_recover_isolate
                    else -> 0
                }
                val detail = if (setup == 0) "" else stringResource(setup)
                if (detail.isNotEmpty()) Text(detail)
                if (state.on("bundled")) {
                    val label = if (legacy) R.string.vps_recover else R.string.vps_install
                    val subject = listOfNotNull(id, names, detail).filter { it.isNotBlank() }.joinToString("\n")
                    Action(label) { confirm(label, info, subject) { change { call("install") } } }
                }
                else Text(stringResource(R.string.vps_package))
            }
            else -> {
                Text(stringResource(if (state.on("enabled")) R.string.vps_auto_on else R.string.vps_auto_off))
                if (!state.on("linger")) Text(stringResource(R.string.vps_linger))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (active) Control(R.string.vps_stop, "stop", R.string.vps_stop_info)
                    else if (!state.on("failed")) Control(R.string.vps_start, "start")
                    Control(R.string.vps_restart, "restart", R.string.vps_restart_info)
                    if (state.on("enabled")) Control(R.string.vps_disable, "disable")
                    else if (active && state.on("linger")) Control(R.string.vps_enable, "enable")
                }
            }
        }
    }
    if (!allowed) return
    if (active) {
        PreferenceBlock {
            Menu(R.string.vps_assistants) { assistants() }
            Menu(R.string.peer_title) { collaborate() }
            if (!pending) Menu(R.string.web_access) { webAccess() }
            Menu(R.string.vps_providers) { providers() }
            Menu(R.string.vps_skills) { skills() }
            Menu(R.string.vps_tasks) { tasks() }
        }
    }
    if (installed) Menu(R.string.vps_logs) { logs() }
    SectionCard(stringResource(R.string.vps_management)) {
        if (installed && !pending) {
            when {
                !state.on("bundled") -> Text(stringResource(R.string.vps_package))
                state.on("update") -> Control(R.string.vps_upgrade, "upgrade", R.string.vps_switch_info)
                else -> Text(stringResource(R.string.vps_current))
            }
        }
        Control(R.string.vps_revoke, "revoke", R.string.vps_revoke_info)
        if (installed && !pending) Control(R.string.vps_uninstall, "uninstall", R.string.vps_uninstall_info)
    }
}
