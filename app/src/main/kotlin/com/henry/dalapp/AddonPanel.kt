package com.henry.dalapp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private val AddonAction.label get() = when (this) {
    AddonAction.INSTALL -> R.string.addon_install_one
    AddonAction.ENABLE -> R.string.addon_enable
    AddonAction.DISABLE -> R.string.addon_disable
    AddonAction.REMOVE -> R.string.addon_remove
    AddonAction.UPDATE -> R.string.addon_update
}

@Composable
internal fun AddonPanel(device: WebDevice, state: AddonManager, reload: () -> Unit) {
    var settings by remember { mutableStateOf(false) }
    var sourceEditor by remember { mutableStateOf(false) }
    var confirmRevoke by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<Addon, AddonAction>?>(null) }
    val colors = MaterialTheme.colorScheme
    val styles = MaterialTheme.typography
    val optional = state.optional
    val consent = !optional && state.consent && !state.authorized
    val active = state.active
    val features = if (optional) state.extras else state.core
    val selected = if (optional) features.filter { it.name in state.selected && it.available(state.version, state.inventory[it.name]) } else emptyList()
    val failed = state.problem != 0 || state.sourceProblem || state.source == null
    val unmatched = !failed && !state.busy && features.isNotEmpty() && features.none { it.compatible(state.version) }
    val title = when {
        optional -> R.string.addon_optional
        consent || (state.authorized && active != null) -> R.string.addon_prepare
        else -> R.string.addon_title
    }
    Dialog(onDismissRequest = state::dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.safeDrawingPadding().padding(horizontal = 12.dp, vertical = 10.dp)
            .widthIn(max = 500.dp).heightIn(max = 720.dp).fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(title), style = styles.titleLarge)
                        Text(stringResource(R.string.addon_device, device.name, state.version), style = styles.labelMedium,
                            color = colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (!consent) {
                        IconButton(enabled = !state.busy, onClick = { state.refresh(true) }) {
                            Icon(Icons.Rounded.Refresh, stringResource(if (optional) R.string.addon_refresh else R.string.addon_check_updates))
                        }
                        Box {
                            IconButton(enabled = !state.busy, onClick = { settings = true }) {
                                Icon(Icons.Rounded.MoreVert, stringResource(R.string.addon_settings))
                            }
                            DropdownMenu(expanded = settings, onDismissRequest = { settings = false }) {
                                if (!optional && state.authorized) {
                                    DropdownMenuItem(text = { Text(stringResource(R.string.addon_revoke)) },
                                        onClick = { settings = false; confirmRevoke = true })
                                }
                                DropdownMenuItem(text = { Text(stringResource(R.string.addon_source)) },
                                    onClick = { settings = false; sourceEditor = true })
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    val summary = when {
                        consent -> R.string.addon_consent_note
                        state.checking -> R.string.addon_load
                        optional -> R.string.addon_optional_note
                        active != null -> R.string.addon_preparing_note
                        failed -> R.string.addon_service_unavailable
                        features.isEmpty() -> R.string.addon_no_services
                        state.needsAttention -> R.string.addon_service_attention
                        else -> R.string.addon_service_healthy
                    }
                    val summaryText = if (unmatched) {
                        stringResource(R.string.addon_unverified, state.version,
                            features.flatMap { it.dsh }.distinct().joinToString("、"))
                    } else stringResource(summary)
                    Text(summaryText, style = styles.bodyMedium, color = colors.onSurfaceVariant)
                    if (consent) state.source?.let { source ->
                        Text(stringResource(R.string.addon_consent_source, source.toString()), Modifier.padding(top = 8.dp),
                            style = styles.bodySmall, color = colors.onSurfaceVariant)
                    }
                    if (state.problem != 0) {
                        Text(stringResource(state.problem), Modifier.padding(top = 10.dp), color = colors.error, style = styles.bodySmall)
                    } else if (state.source == null || state.sourceProblem) {
                        Text(stringResource(if (state.sourceProblem) R.string.addon_source_fail else R.string.addon_missing),
                            Modifier.padding(top = 10.dp), color = colors.error, style = styles.bodySmall)
                    }
                    if (!state.checking && state.problem == 0) {
                        Spacer(Modifier.height(12.dp))
                        features.forEach { p -> key(p.name) {
                            HorizontalDivider(color = colors.outlineVariant)
                            AddonRow(state, p, optional, showActions = !consent) { confirm = p to it }
                        } }
                    }
                }
                if (active != null || state.checking) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                    if (active != null) Text(stringResource(R.string.addon_progress, state.step, state.total, active.title.getValue("zh")),
                        Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = styles.labelLarge)
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { if (consent) state.defer() else state.dismiss() }) {
                        Text(stringResource(if (consent) R.string.addon_later else R.string.addon_back))
                    }
                    when {
                        consent -> Button(enabled = !state.busy && !failed, onClick = state::authorize) { Text(stringResource(R.string.addon_prepare_enter)) }
                        active != null && state.installing -> TextButton(onClick = state::stop, enabled = !state.stopping) {
                            Text(stringResource(if (state.stopping) R.string.addon_stopping else R.string.addon_stop))
                        }
                        state.busy -> Unit
                        failed -> Button(onClick = { state.refresh(true) }) { Text(stringResource(R.string.addon_refresh)) }
                        unmatched -> Button(onClick = { state.refresh(true) }) { Text(stringResource(R.string.addon_refresh)) }
                        !optional && !state.authorized && state.canAuthorize -> Button(onClick = state::requestConsent) { Text(stringResource(R.string.addon_authorize)) }
                        !optional && state.repairable -> Button(onClick = state::repair) { Text(stringResource(R.string.addon_repair)) }
                        selected.isNotEmpty() && state.canInstall -> Button(onClick = { state.run(selected, AddonAction.INSTALL) }) {
                            Text(stringResource(R.string.addon_install, selected.size))
                        }
                        state.reloadAvailable -> Button(onClick = { state.dismiss(); reload() }) { Text(stringResource(R.string.addon_reload)) }
                    }
                }
                if (!optional && !consent && state.reloadAvailable && !state.busy && (failed || !state.authorized || state.repairable)) {
                    TextButton(onClick = { state.dismiss(); reload() }, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.addon_reload)) }
                }
            }
        }
    }
    if (confirmRevoke) {
        AlertDialog(onDismissRequest = { confirmRevoke = false }, title = { Text(stringResource(R.string.addon_revoke_question)) },
            text = { Text(stringResource(R.string.addon_revoke_note)) },
            confirmButton = { TextButton(onClick = { confirmRevoke = false; state.revoke() }) { Text(stringResource(R.string.addon_revoke)) } },
            dismissButton = { TextButton(onClick = { confirmRevoke = false }) { Text(stringResource(R.string.web_cancel)) } })
    }
    if (sourceEditor) AddonSourceEditor(device, state) { sourceEditor = false }
    confirm?.let { (addon, action) ->
        val verb = stringResource(action.label)
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(stringResource(R.string.addon_confirm, device.name, verb, addon.title.getValue("zh"))) },
            text = { Text(stringResource(R.string.addon_intro)) }, confirmButton = {
                TextButton(onClick = { confirm = null; state.run(listOf(addon), action) }) { Text(verb) }
            }, dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.web_cancel)) } })
    }
}

@Composable
private fun AddonSourceEditor(device: WebDevice, state: AddonManager, dismiss: () -> Unit) {
    var url by remember { mutableStateOf(state.address) }
    val valid = AddonSource.validate(url.trim(), device.root) != null
    AlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(R.string.addon_source)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(stringResource(R.string.addon_source_trust), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(url, { url = it }, modifier = Modifier.padding(top = 12.dp), maxLines = 4,
                isError = !valid && url.isNotEmpty(), supportingText = {
                    if (!valid && url.isNotEmpty()) Text(stringResource(R.string.addon_invalid_url))
                })
        } }, confirmButton = { TextButton(enabled = valid, onClick = { dismiss(); state.refresh(true, url.trim()) }) {
            Text(stringResource(R.string.web_save)) } }, dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.web_cancel)) } })
}

@Composable
private fun AddonRow(state: AddonManager, p: Addon, optional: Boolean, showActions: Boolean, onAction: (AddonAction) -> Unit) {
    val installed = state.inventory[p.name]
    val supported = p.compatible(state.version)
    val chosen = p.name in state.selected && installed == null
    val selectable = optional && installed == null && supported && state.canInstall
    val styles = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val title = p.title.getValue("zh")
    val toggle = if (selectable) Modifier.toggleable(chosen, role = Role.Checkbox, onValueChange = { state.toggle(p) }) else Modifier
    Row(Modifier.fillMaxWidth().then(toggle).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = styles.titleSmall)
            Text(p.description.getValue("zh"), style = styles.bodySmall, color = colors.onSurfaceVariant)
            val status = when {
                installed == null -> if (supported) R.string.addon_not_installed else R.string.addon_incompatible
                installed.broken -> R.string.addon_broken
                !installed.enabled -> R.string.addon_disabled
                state.needsUpdate(p) -> R.string.addon_update_available
                !optional && state.healthy(p) -> R.string.addon_healthy
                else -> R.string.addon_active
            }
            Text(stringResource(status), style = styles.labelMedium,
                color = if (supported && installed != null && installed.enabled && !installed.broken) colors.primary else colors.onSurfaceVariant)
            if (installed != null && !supported && !state.sourceProblem && state.source != null) {
                Text(stringResource(R.string.addon_incompatible), style = styles.bodySmall, color = colors.onSurfaceVariant)
            }
            val note = state.outcomes[p.name]
            if (note != null && note != R.string.addon_done) Text(stringResource(note), style = styles.bodySmall, color = colors.error)
        }
        when {
            state.active?.name == p.name -> CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
            optional && installed == null -> Checkbox(checked = chosen, enabled = selectable, onCheckedChange = null, modifier = Modifier.padding(12.dp))
            showActions && installed != null && !installed.locked -> {
                val actions = buildList {
                    if (installed.enabled) add(AddonAction.DISABLE) else if (supported && installed.version == p.version) add(AddonAction.ENABLE)
                    if (state.canUpdate(p)) add(AddonAction.UPDATE)
                    if (installed.removable) add(AddonAction.REMOVE)
                }
                if (actions.isNotEmpty()) Box {
                    var open by remember { mutableStateOf(false) }
                    IconButton(enabled = !state.busy, onClick = { open = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.addon_action, title)) }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        actions.forEach { action -> DropdownMenuItem(text = { Text(stringResource(action.label)) }, onClick = { open = false; onAction(action) }) }
                    }
                }
            }
        }
    }
}
