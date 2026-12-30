package com.henry.dalapp.integration

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.Process
import android.widget.Toast
import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.henry.dalapp.*
import kotlinx.serialization.json.JsonObject
import java.util.UUID

internal class PhoneEntry(
    val target: String? = null,
    val thread: Long? = null,
    val capture: String? = null,
    val text: String = "",
    val files: List<Uri> = emptyList(),
    val task: JsonObject? = null,
    val dsh: Boolean = false,
    val dshDevice: String? = null,
    val suggested: String? = null,
)

// An exported ACTION_SEND or VIEW can never authorize opening the microphone,
// camera, or appending content to a caller-selected draft.
private val handoffs = mutableMapOf<String, PhoneEntry>()
internal fun Context.showInApp(entry: PhoneEntry) {
    val nonce = UUID.randomUUID().toString()
    handoffs[nonce] = entry
    try { startActivity(Intent(this, MainActivity::class.java).setAction(nonce)) }
    catch (error: Exception) { handoffs.remove(nonce); throw error }
}

internal const val CHOOSE = "dalapp.chat.CHOOSE"

private const val SHARE_STATE = "unconfirmed_shares"
private const val CAPACITY = 4

// Keep only live entry references across rotation. A fresh process can restore
// unconfirmed chooser input, never a command, destination, or staged copy.
internal class PhoneEntries(saved: SavedStateHandle) : ViewModel() {
    private val queue = mutableStateListOf<PhoneEntry>()
    val head get() = queue.firstOrNull()
    private var recovery = saved.remove<Bundle>(SHARE_STATE)

    init {
        saved.setSavedStateProvider(SHARE_STATE, object : androidx.savedstate.SavedStateRegistry.SavedStateProvider {
            override fun saveState(): Bundle = snapshot()
        })
    }

    private fun snapshot(): Bundle {
        val snapshot = Bundle()
        var budget = 128 * 1024
        queue.forEachIndexed { index, item ->
            if (item.target != null || (item.text.isBlank() && item.files.isEmpty())) return@forEachIndexed
            val data = Bundle().apply {
                putString("body", item.text)
                putString("suggested", item.suggested)
                putStringArrayList("files", ArrayList(item.files.map(Uri::toString)))
            }
            val parcel = Parcel.obtain()
            val bytes = try { parcel.writeBundle(data); parcel.dataSize() } finally { parcel.recycle() }
            if (bytes > budget) snapshot.putBoolean("lost", true)
            else {
                budget -= bytes
                snapshot.putBundle(index.toString(), data)
            }
        }
        return snapshot
    }

    fun restore(context: Context) {
        val snapshot = recovery
        recovery = null
        var lost = snapshot?.getBoolean("lost") == true
        if (snapshot != null) repeat(CAPACITY) { index ->
            val data = snapshot.getBundle(index.toString()) ?: return@repeat
            queue.add(PhoneEntry(text = data.getString("body").orEmpty(),
                files = data.getStringArrayList("files").orEmpty().map(Uri::parse),
                suggested = data.getString("suggested")))
        }
        queue.removeAll { entry ->
            try { context.requireReadable(entry.files); false }
            catch (_: RuntimeException) { lost = true; true }
        }
        if (lost) Toast.makeText(context, R.string.entry_restore_failed, Toast.LENGTH_LONG).show()
    }

    fun receive(context: Context, intent: Intent) {
        try {
            val item = context.readEntry(intent) ?: return
            if (queue.size < CAPACITY) queue.add(item)
            else Toast.makeText(context, R.string.entry_queue_full, Toast.LENGTH_LONG).show()
        } catch (_: RuntimeException) {
            Toast.makeText(context, R.string.entry_read_failed, Toast.LENGTH_LONG).show()
        }
    }

    fun finish(item: PhoneEntry) {
        if (head === item) queue.removeAt(0)
    }
}

@Suppress("DEPRECATION")
internal fun Context.readEntry(intent: Intent): PhoneEntry? {
    intent.action?.let { handoffs.remove(it) }?.let { return it }
    if (intent.action == OPEN_DSH) return PhoneEntry(dsh = true, dshDevice = intent.data
        ?.takeIf { it.scheme == "dalapp-dsh" && it.authority == "open" }?.lastPathSegment)
    if (intent.action == CHOOSE) return PhoneEntry()
    intent.taskLink()?.let { return PhoneEntry(task = it) }
    intent.data?.takeIf { it.scheme == "dalapp-chat" && it.authority == "open" }?.let {
        val path = it.pathSegments
        require(path.size in 1..2)
        return PhoneEntry(path.first(), path.getOrNull(1)?.toLong())
    }
    if (intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_PROCESS_TEXT, Intent.ACTION_VIEW)) return null
    val files = linkedSetOf<Uri>()
    var body = intent.getCharSequenceExtra(if (intent.action == Intent.ACTION_PROCESS_TEXT)
        Intent.EXTRA_PROCESS_TEXT else Intent.EXTRA_TEXT)?.toString().orEmpty()
    if (intent.action == Intent.ACTION_VIEW) files += requireNotNull(intent.data)
    else {
        when (val streams = intent.extras?.get(Intent.EXTRA_STREAM)) {
            null -> Unit
            is Uri -> files += streams
            is List<*> -> { require(streams.size <= 10); streams.forEach { files += it as Uri } }
            else -> throw IllegalArgumentException()
        }
        intent.clipData?.let { clip ->
            require(clip.itemCount <= 10)
            val texts = mutableListOf<String>()
            for (i in 0 until clip.itemCount) {
                val item = clip.getItemAt(i)
                item.uri?.let { files += it }
                if (body.isEmpty()) item.text?.let { texts += it.toString() }
            }
            if (body.isEmpty()) body = texts.joinToString("\n")
        }
    }
    require(files.size <= 10 && (files.isNotEmpty() || body.isNotBlank()))
    requireReadable(files)
    val hint = intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)
        ?.takeIf { it.startsWith(SHARE_PREFIX) }?.removePrefix(SHARE_PREFIX)
    return PhoneEntry(text = body, files = files.toList(), suggested = hint)
}

internal fun Context.requireReadable(files: Collection<Uri>) {
    for (uri in files) {
        val authority = requireNotNull(uri.authority)
        require(uri.scheme == "content" && '@' !in authority && authority != "$packageName.fileprovider")
        require(checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            == PackageManager.PERMISSION_GRANTED)
    }
}
