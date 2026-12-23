package com.henry.dalapp.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.storage.HostedClearReceipt
import com.henry.dalapp.storage.HostedDraft
import com.henry.dalapp.storage.HostedDraftStore
import com.henry.dalapp.storage.HostedShareCapacityException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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
    var committing by mutableStateOf(false)
        private set
    private var persisted = HostedDraft()
    private var writer: Job? = null
    private var disposed = false

    suspend fun load(): HostedClearReceipt? {
        check(!ready)
        val clear = store.pendingClear()
        persisted = store.load()
        check(clear == null || persisted.sending == null)
        value = persisted
        ready = true
        return clear
    }

    suspend fun markClear(receipt: HostedClearReceipt) {
        check(ready && !disposed && value.sending == null)
        // A just-resolved send may still have its older marker on disk.
        writer?.join()
        check(!disposed && persisted.sending == null)
        store.markClear(receipt)
    }

    suspend fun resolveClear(operation: String) = store.resolveClear(operation)

    private fun change(next: HostedDraft) {
        if (!ready || disposed) return
        value = next
        if (committing || writer?.isActive == true) return
        writer = scope.launch {
            try {
                while (persisted != value) {
                    val old = persisted
                    val snapshot = value
                    store.save(snapshot, expected = old)
                    persisted = snapshot
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue(R.string.host_draft_save_error) }
        }
    }

    fun text(text: String) { if (!committing && value.sending == null) change(value.copy(text = text)) }
    fun remove(file: MessageAttachment) { if (!committing && value.sending == null) change(value.copy(files = value.files - file)) }

    suspend fun appendShare(item: SystemDraft): DraftImportResult {
        if (disposed || item.action != "compose") return DraftImportResult.Obsolete
        if (!ready) return DraftImportResult.Wait
        if (item.id in persisted.completedShares) return DraftImportResult.Committed
        if (importing || value.sending != null) return DraftImportResult.Wait
        val uris = item.files.distinct()
        importing = true
        try {
            val committed = try { store.committedShare(item.id) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { return DraftImportResult.SaveFailed }
            if (disposed) return DraftImportResult.Obsolete
            if (committed != null) {
                // Recover an uncertain commit before allowing another writer to replace its state.
                persisted = committed
                if (item.id !in value.completedShares) value = committed
                return DraftImportResult.Committed
            }
            if (!value.hasShareRoom(item.text, uris.size)) return DraftImportResult.Full
            return store.withShareFiles(uris) { files ->
                while (true) {
                    val active = writer?.takeIf { it.isActive } ?: break
                    active.join()
                }
                currentCoroutineContext().ensureActive()
                if (disposed) return@withShareFiles DraftImportResult.Obsolete
                if (value.sending != null) return@withShareFiles DraftImportResult.Wait
                val before = value
                if (!before.hasShareRoom(item.text, files.size, files.sumOf { it.sizeBytes }) || files.any { it.sizeBytes <= 0 }) {
                    return@withShareFiles DraftImportResult.Full
                }
                committing = true
                try {
                    // No cancellation between durable commit and the in-memory record of its result.
                    withContext(NonCancellable) {
                        val old = persisted
                        val next = try { store.commitShare(before, item.id, item.text, files, expected = old) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            // A durable rename can succeed even if its verification read failed.
                            val recovered = try { store.committedShare(item.id) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { null }
                            recovered ?: return@withContext DraftImportResult.SaveFailed
                        }
                        persisted = next
                        if (!disposed) value = next
                        DraftImportResult.Committed
                    }
                } finally {
                    committing = false
                    if (disposed) { disposed = false; retire() }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: HostedShareCapacityException) { return DraftImportResult.Full }
        catch (_: Exception) { return DraftImportResult.ImportFailed }
        finally { importing = false }
    }

    suspend fun markSending(run: String) {
        check(ready && !importing && !disposed && value.sending == null)
        change(value.copy(sending = run))
        writer?.join()
        check(persisted == value && persisted.sending == run)
    }

    fun resolve(run: String, sent: Boolean) {
        if (value.sending == run) change(if (sent) value.clearContent() else value.copy(sending = null))
    }

    fun retire() {
        if (!committing) change(HostedDraft())
        disposed = true
    }
}

internal fun HostedDraft.hasShareRoom(extra: String, count: Int, bytes: Long = 0L): Boolean {
    val textLength = (if (text.isBlank()) 0L else text.length.toLong()) + (if (extra.isBlank()) 0L else extra.length.toLong()) +
        (if (text.isNotBlank() && extra.isNotBlank()) 1 else 0)
    return textLength <= HostWire.MAX_CHAT_CHARS &&
        HostUpload.fitsBatch(files.size + count, files.sumOf { it.sizeBytes } + bytes)
}