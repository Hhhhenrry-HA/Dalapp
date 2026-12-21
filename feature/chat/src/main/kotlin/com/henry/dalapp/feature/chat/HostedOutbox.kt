package com.henry.dalapp.feature.chat

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.storage.HostedDraft
import com.henry.dalapp.storage.HostedDraftStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A private local copy remains authoritative until the server acknowledges the exact run. */
internal class HostedOutbox(
    private val scope: CoroutineScope, private val store: HostedDraftStore, private val issue: (Int) -> Unit,
) {
    var value by mutableStateOf(HostedDraft())
        private set
    var ready by mutableStateOf(false)
        private set
    var importing by mutableStateOf(false)
        private set
    private var persisted = HostedDraft()
    private var writer: Job? = null
    private var disposed = false

    suspend fun load(): String? {
        if (!ready) {
            persisted = store.load()
            value = persisted
            ready = true
        }
        return value.sending
    }

    private fun change(next: HostedDraft) {
        if (!ready || disposed) return
        value = next
        if (writer?.isActive == true) return
        writer = scope.launch {
            try {
                while (persisted != value) {
                    val before = persisted
                    val snapshot = value
                    store.save(snapshot)
                    persisted = snapshot
                    for (removed in before.files - snapshot.files.toSet()) store.importer.discard(removed)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue(R.string.host_draft_save_error) }
        }
    }

    fun text(text: String) = change(value.copy(text = text))
    fun remove(file: MessageAttachment) = change(value.copy(files = value.files - file))
    fun add(uris: List<Uri>): Boolean {
        if (!ready || disposed || importing || value.sending != null) return false
        val selected = uris.distinct()
        if (selected.isEmpty()) return true
        if (value.files.size + selected.size > HostUpload.MAX_FILES) {
            issue(R.string.host_draft_limit)
            return false
        }
        importing = true
        scope.launch {
            try {
                for (uri in selected) {
                    if (disposed) break
                    try {
                        val file = store.importer.import(uri)
                        if (disposed || file.sizeBytes <= 0L || value.files.sumOf { it.sizeBytes } + file.sizeBytes > HostUpload.MAX_BATCH_BYTES) {
                            store.importer.discard(file)
                            if (!disposed) issue(R.string.host_draft_limit)
                        } else {
                            change(value.copy(files = value.files + file))
                            writer?.join()
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { issue(R.string.host_draft_import_error) }
                }
            } finally { importing = false }
        }
        return true
    }

    suspend fun markSending(run: String) {
        check(ready && !importing && !disposed && value.sending == null)
        change(value.copy(sending = run))
        writer?.join()
        check(persisted == value && persisted.sending == run)
    }

    fun resolve(run: String, sent: Boolean) {
        if (value.sending == run) change(if (sent) HostedDraft() else value.copy(sending = null))
    }

    fun retire() {
        change(HostedDraft())
        disposed = true
    }
}
