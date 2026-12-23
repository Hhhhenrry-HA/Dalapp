package com.henry.dalapp.integration

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.R
import com.henry.dalapp.TaskNotificationTarget
import com.henry.dalapp.feature.chat.LocalChat
import com.henry.dalapp.feature.chat.SystemDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A cancelled browser exit suspends the deep link, not the current chat. Retry is explicit. */
internal class PendingLinks {
    private val notices = mutableStateListOf<TaskNotificationTarget>()
    private var paused by mutableStateOf(false)
    val active get() = notices.firstOrNull()?.takeUnless { paused }
    val deferred get() = notices.firstOrNull()?.takeIf { paused }
    fun post(target: TaskNotificationTarget) {
        if (target !in notices) notices.add(target)
        if (notices.first() == target) paused = false
    }
    fun defer(target: TaskNotificationTarget) { if (active == target) paused = true }
    fun resume(target: TaskNotificationTarget) { if (deferred == target) paused = false }
    fun consume(target: TaskNotificationTarget) {
        if (notices.firstOrNull() != target) return
        notices.removeAt(0)
        // Do not immediately replace a destination just opened for a different notification.
        paused = notices.isNotEmpty()
    }

    var devicesRequested by mutableStateOf(false)
        private set
    var devicesDeferred by mutableStateOf(false)
        private set
    fun requestDevices() { devicesRequested = true; devicesDeferred = false }
    fun deferDevices() { if (devicesRequested) devicesDeferred = true }
    fun finishDevices() { devicesRequested = false; devicesDeferred = false }
}

/** Retain live requests across recreation. Only unconfirmed input belongs in saved state;
 * never replay a file operation, camera, voice action or an acknowledged hand-off. */
internal class SystemEntryCoordinator(saved: SavedStateHandle) : ViewModel() {
    val notifications = PendingLinks()
    private val queue = mutableStateListOf<Incoming>()
    enum class Import { SKILL, BACKUP }
    private var importing by mutableStateOf<Import?>(null)
    data class WorkspaceImportOperation(val entryId: String, val result: WorkspaceImportResult? = null)
    var workspaceImport by mutableStateOf<WorkspaceImportOperation?>(null)
        private set
    val head get() = queue.firstOrNull()
    val activeEntryId get() = workspaceImport?.entryId ?: head?.id
    val skillImport get() = head?.files?.singleOrNull()?.takeIf { importing == Import.SKILL }
    val backupImport get() = head?.files?.singleOrNull()?.takeIf { importing == Import.BACKUP }

    private var restored = saved.remove<Bundle>(STATE)

    init {
        saved.setSavedStateProvider(STATE, object : androidx.savedstate.SavedStateRegistry.SavedStateProvider {
            override fun saveState(): Bundle = snapshot()
        })
    }

    internal fun snapshot(): Bundle {
        val result = Bundle()
        var remaining = 128 * 1024 // Leave the rest of the Activity's Binder budget for navigation and UI.
        for ((index, item) in queue.withIndex()) {
            val data = Bundle().apply {
                putString("id", item.id)
                putString("text", item.text)
                putString("target", item.target)
                putStringArrayList("files", ArrayList(item.files.map(Uri::toString)))
            }
            val parcel = Parcel.obtain()
            val bytes = try { parcel.writeBundle(data); parcel.dataSize() } finally { parcel.recycle() }
            if (bytes > remaining) result.putBoolean("omitted", true) else {
                remaining -= bytes
                result.putBundle(index.toString(), data)
            }
        }
        return result
    }

    fun restore(context: Context, snapshot: Bundle? = restored) {
        val state = snapshot ?: return
        restored = null
        var lost = state.getBoolean("omitted")
        repeat(CAPACITY) { index ->
            val data = state.getBundle(index.toString()) ?: return@repeat
            val files = data.getStringArrayList("files").orEmpty().map(Uri::parse)
            val text = data.getString("text").orEmpty()
            if (files.isEmpty() && text.isBlank()) return@repeat
            try {
                requireReadable(context, files)
                queue.add(Incoming(text, files, data.getString("target"), id = requireNotNull(data.getString("id"))))
            } catch (_: RuntimeException) { lost = true }
        }
        if (lost) context.message(R.string.entry_restore_failed)
    }

    fun receive(context: Context, intent: Intent) {
        try {
            val item = readIncoming(context, intent) ?: return
            if (queue.size >= CAPACITY) context.message(R.string.entry_queue_full) else queue.add(item)
        } catch (_: RuntimeException) { context.message(R.string.entry_read_failed) }
    }

    fun finish(id: String) {
        if (head?.id != id) return
        importing = null
        queue.removeAt(0)
    }

    val choosing get() = importing == null && workspaceImport == null
    fun beginImport(kind: Import) { importing = kind }
    fun leaveImport() { importing = null }

    fun submitWorkspaceImport(id: String, write: suspend (List<Uri>) -> WorkspaceImportResult): Boolean {
        val item = head ?: return false
        if (item.id != id || !choosing || item.text.isNotEmpty() || item.files.size !in 1..MAX_WORKSPACE_IMPORT_FILES) return false

        // Consume the confirmation before any write so saved state cannot restore it as pending.
        val operation = WorkspaceImportOperation(item.id)
        workspaceImport = operation
        finish(item.id)
        viewModelScope.launch {
            workspaceImport = operation.copy(result = write(item.files))
        }
        return true
    }

    fun dismissWorkspaceImport(id: String) {
        val operation = workspaceImport ?: return
        if (operation.entryId == id && operation.result != null) workspaceImport = null
    }

    fun accept(context: Context, item: Incoming, target: SystemTarget, chat: LocalChat): Boolean {
        if (head?.id != item.id || !choosing || !item.accepts(target)) return false
        try { requireReadable(context, item.files) } catch (_: RuntimeException) {
            context.message(R.string.entry_restore_failed)
            return false
        }
        val mode = if (item.mode == "choose") "compose" else item.mode
        if (item.files.isNotEmpty() || item.text.isNotBlank() || mode != "compose") {
            val waiting = target.id in chat.systemDrafts.value
            if (!chat.offerSystemDraft(SystemDraft(target.id, item.text, item.files, mode, item.id))) return false
            if (waiting) context.message(R.string.entry_waiting)
        }
        finish(item.id)
        return true
    }

    private fun Context.message(resource: Int) = Toast.makeText(this, resource, Toast.LENGTH_LONG).show()
    private companion object {
        const val STATE = "unconfirmed_entries"
        const val CAPACITY = 4
    }
}

@Composable
internal fun SystemEntryCoordinator.Present(
    targets: List<SystemTarget>, ready: Boolean, chat: LocalChat,
    beforeLeave: (String?, () -> Unit, () -> Unit) -> Unit,
    onSkill: () -> Unit, onBackup: () -> Unit, onDevice: () -> Unit, navigate: (SystemTarget) -> Unit,
) {
    val operation = workspaceImport
    if (operation != null) {
        key(operation.entryId) {
            WorkspaceImportStatus(operation.result) { dismissWorkspaceImport(operation.entryId) }
        }
        return
    }
    val item = head ?: return
    if (!choosing) return
    val context = LocalContext.current
    val currentTargets by rememberUpdatedState(targets)
    val enabled by rememberUpdatedState(ready)
    key(item.id) {
        fun guarded(target: String?, cancel: () -> Unit = {}, commit: () -> Unit) = beforeLeave(target, cancel) {
            if (head?.id == item.id && choosing) commit()
        }
        // A cancelled shortcut returns to the chooser. Do not consume the FIFO head or launch a
        // second confirmation while the first one is open.
        var chooseInstead by remember { mutableStateOf(false) }
        val direct = targets.firstOrNull { it.id == item.target && item.navigationOnly }
        if (direct != null && ready && !chooseInstead) {
            LaunchedEffect(item.id, direct.id) {
                guarded(direct.id, cancel = { chooseInstead = true }) {
                    val live = currentTargets.singleOrNull { it.id == direct.id }
                    if (enabled && live != null) {
                        finish(item.id)
                        navigate(live)
                    } else chooseInstead = true
                }
            }
        } else {
            IncomingDialog(item, targets, ready, { if (choosing) finish(item.id) },
                skill = { guarded(null) { beginImport(SystemEntryCoordinator.Import.SKILL); onSkill() } },
                backup = { guarded(null) { beginImport(SystemEntryCoordinator.Import.BACKUP); onBackup() } },
                device = { guarded(null) { finish(item.id); onDevice() } },
                importWorkspace = { owner ->
                    val app = context.applicationContext as DalappApplication
                    submitWorkspaceImport(item.id) { files ->
                        withContext(Dispatchers.IO) { importSharedFiles(app, app.graph.storage, owner, files) }
                    }
                },
                open = { targetId, rejected -> guarded(targetId) {
                    val live = currentTargets.singleOrNull { it.id == targetId }
                    if (enabled && live != null && accept(context, item, live, chat)) navigate(live) else rejected()
                } })
        }
    }
}
