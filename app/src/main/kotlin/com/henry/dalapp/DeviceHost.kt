package com.henry.dalapp

import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.IOException

private const val OPEN_DEVICES = "com.henry.dalapp.OPEN_DEVICES"

internal fun Intent.opensDevices() = action == OPEN_DEVICES

internal data class DshEntry(val label: Int, val open: () -> Unit)

internal fun DeviceBook.dshEntry(login: () -> Unit, switch: () -> Unit): DshEntry =
    if (devices.isEmpty()) DshEntry(R.string.web_sign_in_dsh, login)
    else DshEntry(R.string.web_switch_dsh, switch)

@Composable
internal fun MainActivity.DeviceHost(
    beforeLeave: com.henry.dalapp.feature.chat.browser.ChatExitRequest, incoming: String?, onRemoteOpened: () -> Unit,
    content: @Composable (DshEntry) -> Unit,
) {
    val store = remember { WebDeviceStore(applicationContext) }
    androidx.lifecycle.compose.LifecycleResumeEffect(taskNotifications) {
        taskNotifications.refreshPermission()
        onPauseOrDispose { }
    }
    val shortcuts = remember { getSystemService(ShortcutManager::class.java) }
    var attempt by remember { mutableIntStateOf(0) }
    val books = remember(store) {
        store.book.map { Result.success(it) }.catch { cause ->
            if (cause !is IOException) throw cause
            emit(Result.failure(cause))
        }
    }
    val result by key(attempt) { books.collectAsStateWithLifecycle(initialValue = null) }
    val loaded = result?.getOrNull()
    val links = pendingLinks
    val requested = links.devicesRequested && !links.devicesDeferred
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize()) {
            when {
                result?.isFailure == true -> {
                    // Never pass an unreadable book to the editor as an empty list.
                    content(DshEntry(R.string.web_switch_dsh, links::requestDevices))
                    val remote = notificationTarget as? TaskNotificationTarget.Remote
                    if (incoming == null && (requested || remote != null)) {
                        fun dismiss() {
                            if (requested) links.finishDevices()
                            if (remote != null) links.consume(remote)
                        }
                        AlertDialog(
                            onDismissRequest = ::dismiss,
                            text = { Text(stringResource(R.string.web_load_failed)) },
                            confirmButton = { TextButton(onClick = { attempt++ }) {
                                Text(stringResource(R.string.web_reload_devices))
                            } },
                            dismissButton = { TextButton(onClick = ::dismiss) {
                                Text(stringResource(R.string.web_cancel))
                            } },
                        )
                    }
                }
                loaded == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                else -> {
                    DeviceHome(store, loaded,
                        pin = if (shortcuts?.isRequestPinShortcutSupported == true) ({ pinShortcut(shortcuts) }) else null,
                        links = links, notifications = taskNotifications, target = notificationTarget,
                        beforeLeave = beforeLeave, incoming = incoming, onRemoteOpened = onRemoteOpened, local = content)
                }
            }
            val deferred = links.deferred
            if (incoming == null && (deferred != null || links.devicesDeferred)) {
                Snackbar(modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding(),
                    action = { TextButton(onClick = {
                        if (deferred != null) links.resume(deferred) else links.requestDevices()
                    }) { Text(stringResource(R.string.home_resume_open), color = MaterialTheme.colorScheme.inversePrimary) } },
                    dismissAction = { TextButton(onClick = {
                        if (deferred != null) links.consume(deferred) else links.finishDevices()
                    }) { Text(stringResource(R.string.web_cancel), color = MaterialTheme.colorScheme.inverseOnSurface) } }) {
                    Text(stringResource(if (deferred != null) R.string.home_resume_notification else R.string.home_resume_devices))
                }
            }
            ForegroundTaskReminders(taskNotifications, links::post)
        }
    }
}

/** Scheduled reminders have no chat bubble. Keep them actionable without posting an Android alert. */
@Composable
private fun BoxScope.ForegroundTaskReminders(notifications: TaskNotifications, open: (TaskNotificationTarget.Local) -> Unit) {
    val host = remember { SnackbarHostState() }
    val visible by notifications.appVisible.collectAsState()
    if (!visible) return
    val reminders by notifications.reminders.collectAsStateWithLifecycle()
    val item = reminders.firstOrNull() ?: return
    val action = stringResource(R.string.task_notice_view)
    LaunchedEffect(item) {
        val result = host.showSnackbar(item.title, actionLabel = action, withDismissAction = true, duration = SnackbarDuration.Long)
        notifications.dismissReminder(item)
        if (result == SnackbarResult.ActionPerformed) open(item.target)
    }
    SnackbarHost(host, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().imePadding())
}

private fun MainActivity.pinShortcut(manager: ShortcutManager) {
    val shortcut = ShortcutInfo.Builder(this, "remote_sessions")
        .setShortLabel(getString(R.string.web_pinned_label))
        .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
        .setIntent(Intent(this, MainActivity::class.java).setAction(OPEN_DEVICES))
        .build()
    if (!manager.requestPinShortcut(shortcut, null)) Toast.makeText(this, R.string.web_pin_error, Toast.LENGTH_SHORT).show()
}

internal sealed interface DeviceDialog {
    data object Add : DeviceDialog
    data class Rename(val device: WebDevice) : DeviceDialog
    data class Login(val device: WebDevice) : DeviceDialog
    data class Remove(val device: WebDevice) : DeviceDialog
    data class Replace(
        val device: WebDevice, val launch: WebLaunch, val evictedName: String, val evictedRoot: String,
        val notice: TaskNotificationTarget.Remote?,
    ) : DeviceDialog
}

private const val RETAINED_DEVICE_LIMIT = 2

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceHome(
    store: WebDeviceStore, book: DeviceBook, pin: (() -> Unit)?,
    links: com.henry.dalapp.integration.PendingLinks, notifications: TaskNotifications,
    target: TaskNotificationTarget?,
    beforeLeave: com.henry.dalapp.feature.chat.browser.ChatExitRequest, incoming: String?, onRemoteOpened: () -> Unit,
    local: @Composable (DshEntry) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val context = androidx.compose.ui.platform.LocalContext.current
    var pages by remember {
        mutableStateOf(listOfNotNull(book.devices.find { it.root == book.activeRoot }?.let { WebLaunch.parse(it.root) }))
    }
    var activeRoot by remember { mutableStateOf(pages.firstOrNull()?.root) }
    val atHome = activeRoot == null
    var showingList by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<DeviceDialog?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun leaveLocal(cancel: () -> Unit, action: () -> Unit) {
        if (atHome && !showingList) beforeLeave(cancel, action) else action()
    }
    val currentIncoming by rememberUpdatedState(incoming)
    val requested = links.devicesRequested && !links.devicesDeferred
    LaunchedEffect(requested, target, incoming, busy) {
        if (!requested || busy) return@LaunchedEffect
        if (target != null || incoming != null || dialog != null) links.deferDevices()
        else leaveLocal(links::deferDevices) {
            if (currentIncoming != null || links.active != null || !links.devicesRequested || links.devicesDeferred) {
                links.deferDevices()
                return@leaveLocal
            }
            links.finishDevices()
            showingList = true
        }
    }
    fun save(change: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                change()
                dialog = null
            } catch (_: IOException) {
                Toast.makeText(context, R.string.web_store_failed, Toast.LENGTH_LONG).show()
            } finally { busy = false }
        }
    }
    val currentBook by rememberUpdatedState(book)
    fun open(device: WebDevice, launch: WebLaunch, confirmed: DeviceDialog.Replace? = null,
        notice: TaskNotificationTarget.Remote? = confirmed?.notice) {
        if (busy) return
        if (notice != null) {
            if (links.active != notice || currentIncoming != null) {
                links.defer(notice)
                return
            }
            if (currentBook.devices.none { it.root == device.root && taskDeviceKey(it.root) == notice.deviceKey }) {
                Toast.makeText(context, R.string.task_notice_device_missing, Toast.LENGTH_SHORT).show()
                links.consume(notice)
                dialog = null
                return
            }
        }
        val existing = pages.find { it.root == device.root }
        val evicted = pages.firstOrNull { it.root != activeRoot }.takeIf { existing == null && pages.size >= RETAINED_DEVICE_LIMIT }
        if (evicted != null && confirmed?.evictedRoot != evicted.root) {
            val name = currentBook.devices.find { it.root == evicted.root }?.name ?: evicted.label
            dialog = DeviceDialog.Replace(device, launch, name, evicted.root, notice)
            return
        }
        fun display() {
            if (atHome) onRemoteOpened()
            val next = if (existing == null || launch.hasToken) launch else existing
            pages = pages.filter { it !== evicted && it !== existing } + next
            activeRoot = device.root
            showingList = false
            dialog = null
        }
        if (notice == null) save { store.open(device); display() }
        else display() // Never register or rename a device from a notification.
    }
    fun deferRemote() { (links.active as? TaskNotificationTarget.Remote)?.let(links::defer) }
    fun switch() {
        deferRemote()
        keyboard?.hide()
        focus.clearFocus(force = true)
        showingList = true
    }
    fun home() = save {
        deferRemote()
        activeRoot = null
        showingList = false
        try {
            store.leave()
        } catch (_: IOException) {
            Toast.makeText(context, R.string.web_leave_failed, Toast.LENGTH_LONG).show()
        }
    }
    // Incoming content owns the chooser until the user has decided where it goes. An unrelated
    // notification must not unload that chooser or instantly replace the newly opened chat.
    LaunchedEffect(incoming, target, busy) {
        if (busy) return@LaunchedEffect
        if (incoming != null) {
            if (target != null) links.defer(target)
            dialog = null
            showingList = false
            if (!atHome) home()
            return@LaunchedEffect
        }
        if (target != null && dialog != null) {
            links.defer(target)
            return@LaunchedEffect
        }
        when (target) {
            is TaskNotificationTarget.Local -> {
                showingList = false
                if (!atHome) home()
            }
            is TaskNotificationTarget.Remote -> {
                val device = book.devices.firstOrNull { taskDeviceKey(it.root) == target.deviceKey }
                val launch = device?.let { WebLaunch.parse(it.root) }
                if (device == null || launch == null) {
                    Toast.makeText(context, R.string.task_notice_device_missing, Toast.LENGTH_SHORT).show()
                    links.consume(target)
                } else leaveLocal({ links.defer(target) }) { open(device, launch, notice = target) }
            }
            null -> Unit
        }
    }
    val networkAvailable = if (pages.isNotEmpty()) rememberDeviceNetwork() else null
    for (current in pages) {
        val device = book.devices.find { it.root == current.root } ?: WebDevice(current.label, current.root)
        key(current) {
            // Use the final IME viewport to avoid laying out the transcript on every animation frame.
            val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout).union(WindowInsets.imeAnimationTarget)
            Box(Modifier.fillMaxSize().windowInsetsPadding(insets)) {
                val notice = (target as? TaskNotificationTarget.Remote)?.takeIf {
                    incoming == null && it.deviceKey == taskDeviceKey(current.root)
                }
                DevicePage(store, device, current, !showingList && activeRoot == current.root, networkAvailable, ::switch, ::home,
                    notifications = notifications, notice = notice, onVisibleNotice = { shown ->
                        if (links.active == shown && currentIncoming == null) {
                            links.consume(shown)
                            Toast.makeText(context, R.string.task_notice_choose_session, Toast.LENGTH_LONG).show()
                        }
                    }) {
                    dialog = DeviceDialog.Login(device)
                }
            }
        }
    }
    if (atHome && !showingList) {
        local(book.dshEntry(login = {
            keyboard?.hide()
            focus.clearFocus(force = true)
            dialog = DeviceDialog.Add
        }, switch = ::switch))
    }
    if (showingList) {
        BackHandler { showingList = false }
        Box(Modifier.fillMaxSize()) {
            DeviceList(book.devices, activeRoot, pages.mapTo(mutableSetOf()) { it.root }, pin, onLocal = ::home,
                onOpen = { device -> WebLaunch.parse(device.root)?.let { open(device, it) } },
                onDialog = { dialog = it })
        }
    }
    val action = dialog ?: return
    DeviceEditor(action, book.devices, busy, dismiss = {
        if (!busy) {
            (action as? DeviceDialog.Replace)?.notice?.let(links::defer)
            dialog = null
        }
    }, onOpen = { device, launch -> open(device, launch, action as? DeviceDialog.Replace) },
        onRename = { device, name -> save { store.rename(device.root, name) } },
        onRemove = { device -> save {
            store.remove(device.root)
            pages = pages.filterNot { it.root == device.root }
            if (activeRoot == device.root) activeRoot = null
        } })
}
