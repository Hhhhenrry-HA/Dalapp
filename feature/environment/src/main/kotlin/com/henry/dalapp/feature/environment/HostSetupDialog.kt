package com.henry.dalapp.feature.environment

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.env.BackendInstallStep
import com.henry.dalapp.env.DalappHostBlocker
import com.henry.dalapp.env.DalappHostInspection
import com.henry.dalapp.env.DalappHostNotReady
import com.henry.dalapp.env.DalappHostOperationUnconfirmed
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.env.SshRemoteWorkspace
import com.henry.dalapp.host.providerDigest
import com.henry.dalapp.storage.HostAlreadyPaired
import com.henry.dalapp.storage.HostFleet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Shared by device settings and chat. The SSH id, not a name, identifies the creation target. */
@Composable
fun HostSetupDialog(
    fleet: HostFleet,
    config: SshEnvironmentConfig,
    onDismiss: () -> Unit,
    onCreateHosted: (String) -> Unit,
    onOpenProviders: () -> Unit,
    assistance: HostSetupAssistance? = null,
    onEditConnection: (() -> Unit)? = null,
    onChooseAnotherServer: (() -> Unit)? = null,
) {
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val profiles by fleet.profiles.collectAsStateWithLifecycle()
    val storageFailed by fleet.storageFailed.collectAsStateWithLifecycle()
    val storageReady by fleet.storageReady.collectAsStateWithLifecycle()
    if (!storageReady) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.host_manage)) },
            text = { Column { HostProgress(R.string.host_storage_loading) } },
            confirmButton = { HostDialogButton(R.string.host_close, onDismiss) },
        )
        return
    }
    key(fleet, config) {
        val device = devices[config.id]
        var setupStarted by remember { mutableStateOf(false) }
        var managing by remember { mutableStateOf(device?.paired == true) }
        var mustInspect by remember { mutableStateOf(false) }
        when {
            storageFailed -> AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(R.string.host_manage)) },
                text = { Text(stringResource(R.string.host_storage_failed)) },
                confirmButton = { HostDialogButton(R.string.host_close, onDismiss) },
            )
            !setupStarted && (managing || device?.paired == true) && device != null -> HostManagementDialog(
                fleet = fleet,
                config = config,
                device = device,
                profiles = profiles,
                onDismiss = onDismiss,
                onCreateHosted = onCreateHosted,
                onOpenProviders = onOpenProviders,
                mustInspect = mustInspect,
                onRequireInspection = { mustInspect = true },
                onRepair = { managing = true; setupStarted = true },
            )
            else -> EnrollmentDialog(
                fleet = fleet,
                config = config,
                profiles = profiles,
                paired = device?.paired == true,
                onStarted = { setupStarted = true },
                onInspected = { if (it.ready) mustInspect = false },
                onDismiss = onDismiss,
                onCreateHosted = onCreateHosted,
                onOpenProviders = onOpenProviders,
                onManage = { managing = true; setupStarted = false },
                assistance = assistance,
                onEditConnection = onEditConnection,
                onChooseAnotherServer = onChooseAnotherServer,
            )
        }
    }
}

@Composable
private fun EnrollmentDialog(
    fleet: HostFleet,
    config: SshEnvironmentConfig,
    profiles: List<ProviderProfile>,
    paired: Boolean,
    onStarted: () -> Unit,
    onInspected: (DalappHostInspection) -> Unit,
    onDismiss: () -> Unit,
    onCreateHosted: (String) -> Unit,
    onOpenProviders: () -> Unit,
    onManage: () -> Unit,
    assistance: HostSetupAssistance?,
    onEditConnection: (() -> Unit)?,
    onChooseAnotherServer: (() -> Unit)?,
) {
    val context = LocalContext.current
    val assets = context.assets
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var candidate by remember { mutableStateOf<String?>(null) }
    var verifiedKey by remember { mutableStateOf<String?>(null) }
    var inspection by remember { mutableStateOf<DalappHostInspection?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<Int?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var confirmRecovery by remember { mutableStateOf(false) }
    var enrollmentReturned by remember { mutableStateOf(false) }
    var neededBytes by remember { mutableStateOf<Long?>(null) }
    var confirmFix by remember { mutableStateOf(false) }
    var stuck by remember { mutableStateOf<HostPreparationStuck?>(null) }
    var choosingAssistant by remember { mutableStateOf(false) }
    val usableProfiles = profiles.filter { it.models.isNotEmpty() }
    val selected = usableProfiles.firstOrNull { it.id == selectedId }
    val result = inspection
    val device = devices[config.id]
    val needsRecovery = result?.blockers?.contains(DalappHostBlocker.DEPLOYMENT_PENDING) == true
    val confirmedModel = selected?.let { profile ->
        device?.grants?.get(profile.id)?.let { it.shared && !it.pending && it.digest == providerDigest(profile) }
    } == true
    val ready = enrollmentReturned && device?.paired == true && device.online && confirmedModel
    val incompatible = selectedId?.let { device?.unsupported?.contains(it) } == true
    val insufficientSpace = result != null && !result.installed &&
        hasInsufficientInstallSpace(result.availableBytes, neededBytes)
    val offered = result?.blockers?.let(::offeredPreparation).orEmpty().takeUnless { insufficientSpace }.orEmpty()
    // The app has nothing left to try: a blocker it never fixes, or a fix it already could not finish.
    val appCannotFix = result != null && (insufficientSpace || (result.blockers.isNotEmpty() && (offered.isEmpty() || stuck != null)))
    val canAskInChat = appCannotFix && !needsDifferentServer(result?.blockers.orEmpty()) &&
        assistance != null && assistance.phoneAssistants.isNotEmpty()
    val canEnroll = result?.ready == true && !insufficientSpace && (!paired || result.installed) &&
        (!result.installed || result.running)

    fun run(progress: Int, onFailure: Int, action: suspend () -> Unit) {
        if (busy != null) return
        onStarted()
        notice = null
        busy = progress
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: SshHostChanged) {
                candidate = null
                verifiedKey = null
                inspection = null
                notice = R.string.host_fingerprint_changed
            } catch (e: DalappHostNotReady) {
                inspection = e.inspection
                notice = onFailure
            } catch (_: DalappHostOperationUnconfirmed) {
                inspection = null
                notice = R.string.host_operation_unconfirmed
            } catch (_: HostAlreadyPaired) {
                notice = R.string.host_already_paired
            } catch (_: Exception) {
                notice = onFailure
            } finally {
                busy = null
            }
        }
    }

    suspend fun refreshInspection(fingerprint: String) {
        inspection = null
        val updated = fleet.inspect(config, fingerprint)
        if (!updated.installed && neededBytes == null) neededBytes = deploymentFootprint(assets)
        inspection = updated.also(onInspected)
    }

    fun inspect(fingerprint: String) = run(R.string.host_inspecting, R.string.host_inspect_failed) {
        stuck = null
        refreshInspection(fingerprint)
    }

    fun fix(fingerprint: String, wanted: Set<DalappHostBlocker>) = run(R.string.host_fixing, R.string.host_inspect_failed) {
        val helper = checkNotNull(assistance)
        stuck = null
        val facts = helper.diagnose(config, fingerprint)
        val applicable = applicablePreparation(wanted, facts)
        var completed = false
        if (applicable.isNotEmpty()) {
            inspection = null
            applyAndReinspect(apply = { helper.apply(config, fingerprint, applicable, neededBytes) }, recheck = { done ->
                completed = done
                refreshInspection(fingerprint)
            })
        }
        val remaining = inspection?.blockers ?: wanted
        if (offeredPreparation(remaining).isNotEmpty()) {
            val commands = manualPreparationCommands(remaining, facts)
            stuck = HostPreparationStuck(stuckReason(facts, attempted = applicable.isNotEmpty() && !completed,
                hasCommands = commands != null), commands)
        }
    }

    fun chatQuestion(): String = buildString {
        appendLine(context.getString(R.string.host_chat_question, config.name))
        result?.let { inspected ->
            val java = inspected.javaVersion?.toString() ?: context.getString(R.string.host_not_found)
            appendLine(context.getString(R.string.host_inspection_platform, inspected.os, inspected.architecture, java))
            inspected.blockers.forEach { appendLine("- " + context.getString(blockerMessage(it))) }
        }
        if (insufficientSpace) appendLine("- " + context.getString(R.string.host_space_insufficient))
        stuck?.let { problem ->
            appendLine(context.getString(problem.reason))
            problem.commands?.let { appendLine(context.getString(R.string.host_chat_commands)); appendLine(it) }
        }
    }.trimEnd()

    fun askInChat(assistantId: String) {
        val helper = assistance ?: return
        val text = chatQuestion()
        onDismiss()
        helper.askInChat(assistantId, text)
    }

    AlertDialog(
        onDismissRequest = { if (busy == null) onDismiss() },
        title = { Text(stringResource(when {
            ready -> R.string.host_ready_title
            result?.installed == true || paired -> R.string.host_pair
            else -> R.string.host_setup
        })) },
        text = {
            HostDialogContent(config) {
                Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    busy?.let { HostProgress(it) }
                    notice?.let { HostMessage(it, error = true) }
                }
                when {
                    ready -> HostMessage(R.string.host_ready_body)
                    enrollmentReturned && incompatible -> HostMessage(R.string.host_setup_needs_upgrade)
                    enrollmentReturned -> HostMessage(R.string.host_setup_waiting_sync)
                    verifiedKey == null -> {
                        val fingerprint = candidate
                        HostMessage(if (fingerprint == null) R.string.host_fingerprint_intro else R.string.host_fingerprint_note)
                        if (fingerprint != null) SelectionContainer { Text(fingerprint, fontFamily = FontFamily.Monospace) }
                    }
                    result != null -> {
                        HostInspectionSummary(result)
                        if (insufficientSpace) HostMessage(R.string.host_space_insufficient, error = true)
                        if (needsDifferentServer(result.blockers) && onChooseAnotherServer != null) {
                            HostDialogButton(R.string.host_choose_other_server, onChooseAnotherServer, enabled = busy == null)
                        }
                        if (offered.isNotEmpty() && stuck == null && assistance != null) {
                            HostDialogButton(R.string.host_fix_for_me, { confirmFix = true }, enabled = busy == null)
                        }
                        stuck?.let { problem ->
                            HostMessage(problem.reason, error = true)
                            problem.commands?.let { SelectionContainer { Text(it, fontFamily = FontFamily.Monospace) } }
                        }
                        if (canAskInChat) {
                            HostDialogButton(R.string.host_ask_in_chat, {
                                val only = assistance?.phoneAssistants?.keys?.singleOrNull()
                                if (only != null) askInChat(only) else choosingAssistant = true
                            }, enabled = busy == null)
                        }
                        if (paired && !result.installed) HostMessage(R.string.host_paired_install_missing, error = true)
                        if (result.installed && !result.running) HostMessage(R.string.host_installed_not_running, error = true)
                        if (canEnroll) {
                            HostMessage(if (result.installed) R.string.host_pair_scope else R.string.host_install_scope)
                            if (usableProfiles.isEmpty()) {
                                HostMessage(R.string.host_services_empty)
                                HostDialogButton(R.string.host_open_providers, onOpenProviders, enabled = busy == null)
                            } else {
                                HostMessage(R.string.host_choose_service)
                                Column(Modifier.selectableGroup()) {
                                    usableProfiles.forEach { profile ->
                                        Row(
                                            Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                                                selected = selectedId == profile.id,
                                                enabled = busy == null,
                                                role = Role.RadioButton,
                                                onClick = { selectedId = profile.id },
                                            ).padding(horizontal = 4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            RadioButton(selected = selectedId == profile.id, onClick = null, enabled = busy == null)
                                            Text(profile.effectiveName())
                                        }
                                    }
                                }
                                if (selected != null) HostMessage(R.string.host_install_key_destination)
                            }
                        }
                    }
                }
                if (!ready && !enrollmentReturned && (notice == R.string.host_inspect_failed || notice == R.string.host_probe_failed) && onEditConnection != null) {
                    HostDialogButton(R.string.host_edit_connection, onEditConnection, enabled = busy == null)
                }
                if (!ready && !enrollmentReturned && device?.paired == true) {
                    HostDialogButton(R.string.host_back_manage, onManage, enabled = busy == null)
                }
            }
        },
        confirmButton = {
            if (busy == null) {
                val fingerprint = verifiedKey
                when {
                    ready -> HostDialogButton(R.string.host_create, { onCreateHosted(config.id) })
                    enrollmentReturned -> HostDialogButton(R.string.host_manage, onManage)
                    fingerprint == null && candidate == null -> HostDialogButton(R.string.host_probe_fingerprint, {
                        run(R.string.host_probing_fingerprint, R.string.host_probe_failed) {
                            val observed = SshRemoteWorkspace.hostFingerprint(config.host, config.port)
                            if (config.assistantHostKey?.let { it != observed } == true) throw SshHostChanged()
                            candidate = observed
                        }
                    })
                    fingerprint == null -> HostDialogButton(R.string.host_confirm_fingerprint, {
                        candidate?.let { verifiedKey = it; inspect(it) }
                    })
                    needsRecovery -> HostDialogButton(R.string.host_recover, { confirmRecovery = true })
                    !canEnroll || notice != null -> HostDialogButton(R.string.host_check_again, { inspect(fingerprint) })
                    selected != null && result != null -> HostDialogButton(
                        if (result.installed) R.string.host_confirm_pair else R.string.host_confirm_install,
                        {
                            run(R.string.host_enrolling, R.string.host_enroll_failed) {
                                inspection = null // A retry always inspects again before choosing install or pair.
                                fleet.enroll(config, fingerprint, selected, result.installed) { step ->
                                    busy = when (step) {
                                        BackendInstallStep.UPLOAD -> R.string.host_step_upload
                                        BackendInstallStep.ACTIVATE -> R.string.host_step_activate
                                        BackendInstallStep.VERIFY -> R.string.host_step_verify
                                        BackendInstallStep.PAIR -> R.string.host_step_pair
                                        BackendInstallStep.SYNC -> R.string.host_syncing
                                    }
                                }
                                enrollmentReturned = true
                            }
                        },
                    )
                }
            }
        },
        dismissButton = { HostDialogButton(R.string.host_close, onDismiss, enabled = busy == null) },
        properties = hostDialogProperties(busy != null),
    )
    if (choosingAssistant && assistance != null) {
        HostPreparationAssistantPicker(assistance.phoneAssistants,
            onDismiss = { choosingAssistant = false },
            onChoose = { assistantId -> choosingAssistant = false; askInChat(assistantId) },
        )
    }
    if (confirmFix && assistance != null) {
        HostPreparationApproval(config, offered, onDismiss = { confirmFix = false }, onApprove = {
            confirmFix = false
            verifiedKey?.let { fix(it, offered) }
        })
    }
    if (confirmRecovery) {
        AlertDialog(
            onDismissRequest = { confirmRecovery = false },
            title = { Text(stringResource(R.string.host_recover)) },
            text = { HostMessage(R.string.host_recover_scope) },
            confirmButton = {
                HostDialogButton(R.string.host_confirm_recovery, {
                    confirmRecovery = false
                    val fingerprint = verifiedKey ?: return@HostDialogButton
                    run(R.string.host_recovering, R.string.host_operation_unconfirmed) {
                        inspection = null
                        fleet.recoverDeployment(config, fingerprint)
                        inspection = fleet.inspect(config, fingerprint).also(onInspected)
                    }
                })
            },
            dismissButton = { HostDialogButton(R.string.host_cancel, { confirmRecovery = false }) },
        )
    }
}

@Composable
private fun HostInspectionSummary(result: DalappHostInspection) {
    val java = result.javaVersion?.toString() ?: stringResource(R.string.host_not_found)
    HostMessage(R.string.host_inspection_platform, result.os, result.architecture, java)
    HostMessage(
        when {
            result.running -> R.string.host_inspection_running
            result.installed -> R.string.host_inspection_stopped
            else -> R.string.host_inspection_absent
        },
    )
    result.availableBytes?.let { HostMessage(R.string.host_inspection_space, it / (1024L * 1024L)) }
    result.blockers.forEach { HostMessage(blockerMessage(it), error = true) }
}

private fun blockerMessage(blocker: DalappHostBlocker): Int = when (blocker) {
    DalappHostBlocker.UNSUPPORTED_OS -> R.string.host_block_os
    DalappHostBlocker.UNSUPPORTED_ARCHITECTURE -> R.string.host_block_arch
    DalappHostBlocker.JAVA_17_REQUIRED -> R.string.host_block_java
    DalappHostBlocker.USER_SYSTEMD_UNAVAILABLE -> R.string.host_block_systemd
    DalappHostBlocker.LINGER_REQUIRED -> R.string.host_block_linger
    DalappHostBlocker.REQUIRED_TOOLS_MISSING -> R.string.host_block_tools
    DalappHostBlocker.INSTALL_PATH_CONFLICT -> R.string.host_block_conflict
    DalappHostBlocker.DEPLOYMENT_PENDING -> R.string.host_block_deployment
    DalappHostBlocker.UNSUPPORTED_DATA -> R.string.host_block_data
}

@Composable
internal fun HostDialogContent(config: SshEnvironmentConfig, content: @Composable () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(config.name, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.host_account, config.username, config.host, config.port))
        content()
    }
}

@Composable
internal fun HostProgress(label: Int) {
    LinearProgressIndicator(Modifier.fillMaxWidth())
    HostMessage(label)
}

@Composable
internal fun HostMessage(label: Int, vararg args: Any, error: Boolean = false) {
    Text(
        stringResource(label, *args),
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun HostDialogButton(label: Int, onClick: () -> Unit, enabled: Boolean = true, danger: Boolean = false) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        if (danger && enabled) Text(stringResource(label), color = MaterialTheme.colorScheme.error)
        else Text(stringResource(label))
    }
}

internal fun hostDialogProperties(busy: Boolean) = androidx.compose.ui.window.DialogProperties(
    dismissOnBackPress = !busy,
    dismissOnClickOutside = !busy,
)
