package com.henry.dalapp.feature.environment

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.agent.identityMarker
import com.henry.dalapp.host.ClientRights
import com.henry.dalapp.host.FamilyEndpoint
import com.henry.dalapp.storage.FamilyAccess
import com.henry.dalapp.storage.FamilyDevice
import com.henry.dalapp.storage.FamilyStatus
import com.henry.dalapp.ui.components.DalappIconButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@Composable
fun FamilyScreen(
    access: FamilyAccess,
    onOpen: (clientId: String, assistantId: String) -> Unit,
    onBack: () -> Unit,
) = key(access) { FamilyContent(access, onOpen, onBack) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FamilyContent(access: FamilyAccess, onOpen: (String, String) -> Unit, onBack: () -> Unit) {
    val directory by access.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var loadAttempt by remember { mutableIntStateOf(0) }
    var loading by remember(loadAttempt) { mutableStateOf(true) }
    var loadThrew by remember(loadAttempt) { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var recheckPermission by remember { mutableStateOf<String?>(null) }
    val retries = remember { mutableStateMapOf<String, Int>() }
    var removeTarget by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf(false) }
    var removeFailed by remember { mutableStateOf(false) }

    LaunchedEffect(lifecycle, loadAttempt) {
        var finished = false
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!finished) {
                try { access.load() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { loadThrew = true }
                currentCoroutineContext().ensureActive()
                finished = true
                loading = false
            }
        }
    }

    val loaded = directory.loaded && !directory.failed && !loadThrew
    val devices = if (loaded && !loading) directory.devices else emptyList()
    var localNetworkGranted by remember(context, lifecycle) { mutableStateOf(context.familyLocalNetworkAllowed()) }
    DisposableEffect(context, lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> localNetworkGranted = context.familyLocalNetworkAllowed() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // Observe every saved device, not just the cards currently composed by LazyColumn.
    val watchFailures = devices.associate { device ->
        val id = device.clientId
        val canUseNetwork = !device.endpoint.requiresFamilyNetwork || localNetworkGranted
        val allowed = canUseNetwork && recheckPermission != id && !(removing && removeTarget == id)
        id to key(id) { ObserveFamilyDevice(access, lifecycle, device, retries[id] ?: 0, allowed) }
    }

    fun retry(id: String) {
        retries[id] = (retries[id] ?: 0) + 1
    }

    val copied = stringResource(R.string.family_application_copied)
    val copyFailed = stringResource(R.string.family_application_copy_failed)
    val applicationGone = stringResource(R.string.family_application_unavailable)
    val openFailed = stringResource(R.string.family_open_unavailable)
    fun notice(text: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(text)
        }
    }

    BackHandler(enabled = !adding && removeTarget == null && recheckPermission == null, onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.family_title), style = MaterialTheme.typography.titleMedium) },
                navigationIcon = { DalappIconButton(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.family_back), onBack) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    HostMessage(R.string.family_intro)
                    if (loaded) Button(onClick = { adding = true }, enabled = !loading) {
                        Text(stringResource(R.string.family_add))
                    }
                    when {
                        loading -> HostProgress(R.string.family_loading)
                        !loaded -> {
                            HostMessage(R.string.family_load_failed, error = true)
                            HostDialogButton(R.string.family_retry, { loadAttempt++ })
                        }
                        devices.isEmpty() -> HostMessage(R.string.family_empty)
                    }
                }
            }
            items(devices, key = { it.clientId }) { device ->
                FamilyDeviceCard(
                    device = device,
                    needsPermission = device.endpoint.requiresFamilyNetwork && !localNetworkGranted,
                    watchFailed = watchFailures[device.clientId] == true,
                    onRecheck = {
                        val current = access.currentDevice(device.clientId)
                        if (current != null) {
                            localNetworkGranted = context.familyLocalNetworkAllowed()
                            if (current.endpoint.requiresFamilyNetwork && !localNetworkGranted) {
                                recheckPermission = current.clientId
                            } else retry(current.clientId)
                        }
                    },
                    onCopy = {
                        val application = access.currentDevice(device.clientId)?.copyableApplication
                        notice(if (application == null) applicationGone else try {
                            copySensitive(context, application)
                            copied
                        } catch (_: RuntimeException) { copyFailed })
                    },
                    onRemove = {
                        removeFailed = false
                        removeTarget = device.clientId
                    },
                    onOpen = { assistantId ->
                        val current = access.currentDevice(device.clientId)
                        if (current != null && current.canOpenFriends && assistantId in current.rights &&
                            current.friends.any { it.id == assistantId } &&
                            (!current.endpoint.requiresFamilyNetwork || context.familyLocalNetworkAllowed())
                        ) onOpen(current.clientId, assistantId) else notice(openFailed)
                    },
                )
            }
        }
    }

    if (adding) FamilyAddDialog(access, onNetworkReady = { localNetworkGranted = context.familyLocalNetworkAllowed() },
        onClose = { adding = false })

    recheckPermission?.let { id ->
        val device = devices.firstOrNull { it.clientId == id }
        if (device == null) {
            LaunchedEffect(id) { recheckPermission = null }
        } else if (deviceNetworkReady(device.endpoint.address, lanDevice = device.endpoint.isLan, onCancel = { recheckPermission = null })) {
            LaunchedEffect(id, device.endpoint) {
                localNetworkGranted = context.familyLocalNetworkAllowed()
                if (localNetworkGranted && access.currentDevice(id)?.endpoint == device.endpoint) retry(id)
                recheckPermission = null
            }
        }
    }

    removeTarget?.let { id ->
        val device = devices.firstOrNull { it.clientId == id }
        if (device == null && !removing) {
            LaunchedEffect(id) { removeTarget = null }
        } else if (device != null) {
            fun close() { if (!removing) removeTarget = null }
            AlertDialog(
                onDismissRequest = ::close,
                properties = hostDialogProperties(removing),
                title = { Text(stringResource(R.string.family_remove)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.family_remove_note, device.label, device.endpoint.displayAddress()))
                        if (removing) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (removeFailed) HostMessage(R.string.family_remove_failed, error = true)
                    }
                },
                confirmButton = {
                    HostDialogButton(R.string.family_remove, {
                        if (!removing && access.currentDevice(id) != null) {
                            removing = true
                            removeFailed = false
                            scope.launch {
                                try {
                                    access.remove(id)
                                    retries.remove(id)
                                    removeTarget = null
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { removeFailed = true }
                                finally { removing = false }
                            }
                        }
                    }, enabled = !removing, danger = true)
                },
                dismissButton = { HostDialogButton(R.string.family_cancel, ::close, enabled = !removing) },
            )
        }
    }
}

/** A returned watch is finished for this attempt, even if the screen later stops and starts. */
@Composable
private fun ObserveFamilyDevice(
    access: FamilyAccess, lifecycle: Lifecycle, device: FamilyDevice, retry: Int, allowed: Boolean,
): Boolean {
    val id = device.clientId
    val context = LocalContext.current
    val attempt by rememberUpdatedState(retry.takeIf { allowed && (device.endpoint.isLan || device.confirmed || retry != 0) })
    var failedAttempt by remember(lifecycle) { mutableStateOf<Int?>(null) }
    LaunchedEffect(lifecycle, id) {
        var finishedAttempt = 0.takeIf { device.status == FamilyStatus.DENIED || device.status == FamilyStatus.IDENTITY_CHANGED }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // collectLatest cancels and joins the old watch before a manual recheck starts.
            snapshotFlow { attempt }.collectLatest { next ->
                if (next == null || next == finishedAttempt) return@collectLatest
                val current = access.currentDevice(id) ?: return@collectLatest
                if (current.endpoint.requiresFamilyNetwork && !context.familyLocalNetworkAllowed()) return@collectLatest
                if (next == 0 && !current.endpoint.isLan && !current.confirmed) return@collectLatest
                try { access.watch(id) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    failedAttempt = next
                }
                currentCoroutineContext().ensureActive()
                finishedAttempt = next
            }
        }
    }
    return failedAttempt == retry
}

internal val FamilyEndpoint.isLan get() = sshUser == null
private val FamilyEndpoint.requiresFamilyNetwork get() =
    (isLan && Build.VERSION.SDK_INT >= 37) || needsLocalNetworkPermission(address, Build.VERSION.SDK_INT)

private fun Context.familyLocalNetworkAllowed(): Boolean = Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

internal fun FamilyEndpoint.displayAddress() = if (':' in address) "[$address]:$port" else "$address:$port"

private fun FamilyAccess.currentDevice(id: String): FamilyDevice? = state.value.let { snapshot ->
    if (!snapshot.loaded || snapshot.failed) null else snapshot.devices.firstOrNull { it.clientId == id }
}

private val FamilyDevice.canOpenFriends get() = confirmed && status == FamilyStatus.ONLINE
private val FamilyDevice.copyableApplication get() = application?.takeIf {
    !endpoint.isLan && !confirmed && it.isNotBlank() && status != FamilyStatus.DENIED && status != FamilyStatus.IDENTITY_CHANGED
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FamilyDeviceCard(
    device: FamilyDevice,
    needsPermission: Boolean,
    watchFailed: Boolean,
    onRecheck: () -> Unit,
    onCopy: () -> Unit,
    onRemove: () -> Unit,
    onOpen: (assistantId: String) -> Unit,
) {
    val applicationReady = device.copyableApplication != null
    val online = device.canOpenFriends && !needsPermission && !watchFailed
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(device.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(device.endpoint.displayAddress(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val status = when {
                needsPermission -> R.string.family_permission_needed
                watchFailed -> R.string.family_watch_failed
                else -> device.statusMessage(applicationReady)
            }
            HostMessage(status, error = watchFailed || device.status == FamilyStatus.IDENTITY_CHANGED || device.status == FamilyStatus.DENIED)
            if (device.checkCode.isNotBlank()) {
                Text(stringResource(R.string.family_check_code), style = MaterialTheme.typography.labelMedium)
                Text(device.checkCode, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (applicationReady) HostDialogButton(R.string.family_application_copy, onCopy)
                if (!online) HostDialogButton(R.string.family_recheck, onRecheck)
                HostDialogButton(R.string.family_remove, onRemove, danger = true)
            }
            if (online) {
                HorizontalDivider()
                Text(stringResource(R.string.family_friends), style = MaterialTheme.typography.titleSmall)
                val visibleFriends = device.friends.filter { it.id in device.rights }
                if (visibleFriends.isEmpty()) HostMessage(R.string.family_no_friends)
                val names = visibleFriends.groupBy({ it.name }, { it.id })
                visibleFriends.forEach { friend ->
                    key(friend.id) {
                        val marker = identityMarker(friend.id, names.getValue(friend.name))
                        val name = if (marker == null) friend.name else stringResource(R.string.family_friend_marker, friend.name, marker)
                        val permissions = familyPermissions(device.rights.getValue(friend.id), device.endpoint.isLan)
                        Surface(onClick = { onOpen(friend.id) }, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
                            ListItem(
                                headlineContent = { Text(name) },
                                supportingContent = { Text(permissions) },
                                trailingContent = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun FamilyDevice.statusMessage(applicationReady: Boolean): Int = when (status) {
    FamilyStatus.SAVED -> if (endpoint.isLan || confirmed) R.string.family_saved else remotePendingMessage(applicationReady)
    FamilyStatus.CONNECTING -> R.string.family_connecting
    FamilyStatus.WAITING -> if (endpoint.isLan) R.string.family_waiting_lan else remotePendingMessage(applicationReady)
    FamilyStatus.UNCONFIRMED -> if (endpoint.isLan) R.string.family_unconfirmed_lan else remotePendingMessage(applicationReady)
    FamilyStatus.ONLINE -> R.string.family_online
    FamilyStatus.OFFLINE -> R.string.family_offline
    FamilyStatus.CHECK_ACCESS -> R.string.family_check_access
    FamilyStatus.IDENTITY_CHANGED -> R.string.family_identity_changed
    FamilyStatus.DENIED -> R.string.family_denied
}

private fun remotePendingMessage(applicationReady: Boolean) =
    if (applicationReady) R.string.family_waiting_remote else R.string.family_waiting_remote_no_application

@Composable
private fun familyPermissions(rights: ClientRights, isLan: Boolean): String {
    val permissions = mutableListOf(stringResource(R.string.host_client_read))
    if (rights.textOnly) permissions += stringResource(R.string.host_client_text_only)
    if (rights.send) permissions += stringResource(R.string.host_client_send)
    if (rights.approve) permissions += stringResource(R.string.host_client_approve)
    if (rights.stop) permissions += stringResource(R.string.host_client_stop)
    if (rights.files) permissions += stringResource(if (isLan) R.string.host_client_files else R.string.host_client_vps_files)
    return permissions.joinToString(" · ")
}
