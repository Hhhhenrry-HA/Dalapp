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
import com.henry.dalapp.R
import com.henry.dalapp.feature.chat.LocalChat
import com.henry.dalapp.feature.chat.SystemDraft

/** Retain live requests across recreation. Only unconfirmed input belongs in saved state;
 * never replay a file operation, camera, voice action or an acknowledged hand-off. */
internal class SystemEntryCoordinator(private val saved: SavedStateHandle) : ViewModel() {
    private val queue = mutableStateListOf<Incoming>()
    private var skill by mutableStateOf(false)
    private var backup by mutableStateOf(false)
    val head get() = queue.firstOrNull()
    val skillImport get() = head?.files?.singleOrNull()?.takeIf { skill }
    val backupImport get() = head?.files?.singleOrNull()?.takeIf { backup }

    private var restored = saved.remove<Bundle>(STATE)

    init {
        saved.setSavedStateProvider(STATE) { snapshot() }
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
        skill = false
        backup = false
        queue.removeAt(0)
    }

    fun leaveImport() { skill = false; backup = false }

    @Composable
    fun Present(targets: List<SystemTarget>, ready: Boolean, chat: LocalChat,
                onSkill: () -> Unit, onBackup: () -> Unit, onDevice: () -> Unit, navigate: (SystemTarget) -> Unit) {
        val item = head ?: return
        if (skill || backup) return
        val context = LocalContext.current
        key(item.id) {
            // All exported intent extras are hints. Only empty navigation may bypass confirmation.
            val direct = targets.firstOrNull { it.id == item.target && item.navigationOnly }
            if (direct != null && ready) {
                LaunchedEffect(item.id, direct.id) { finish(item.id); navigate(direct) }
                return@key
            }
            IncomingDialog(item, targets, ready, { if (!skill && !backup) finish(item.id) },
                skill = { skill = true; onSkill() }, backup = { backup = true; onBackup() }, device = onDevice,
                open = open@{ target ->
                    if (head?.id != item.id || !item.accepts(target) || !ready) return@open false
                    try { requireReadable(context, item.files) } catch (_: RuntimeException) {
                        context.message(R.string.entry_restore_failed)
                        return@open false
                    }
                    val mode = if (item.mode == "choose") "compose" else item.mode
                    if (item.files.isNotEmpty() || item.text.isNotBlank() || mode != "compose") {
                        val waiting = target.id in chat.systemDrafts.value
                        if (!chat.offerSystemDraft(SystemDraft(target.id, item.text, item.files, mode, item.id))) return@open false
                        if (waiting) context.message(R.string.entry_waiting)
                    }
                    navigate(target)
                    true
                })
        }
    }

    private fun Context.message(resource: Int) = Toast.makeText(this, resource, Toast.LENGTH_LONG).show()
    private companion object {
        const val STATE = "unconfirmed_entries"
        const val CAPACITY = 4
    }
}
