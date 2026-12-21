package com.henry.dalapp.feature.environment

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.*
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.MemoryDocEntity
import com.henry.dalapp.storage.uploadAttachments
import com.henry.dalapp.ui.components.FileDelivery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/** The navigation entry captures the full backend identity, never the mutable selected conversation. */
@Composable
fun HostedWorkspaceScreen(
    fleet: HostFleet,
    sshId: String,
    serverId: String,
    assistantId: String,
    onQuoteToChat: (String) -> Unit,
    onAttachToChat: (Uri) -> Unit,
    onBack: () -> Unit,
) {
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val device = devices[sshId]?.takeIf { it.paired && it.serverId == serverId }
        ?: return UnavailableWorkspace(onBack)
    val assistant = device.assistants.singleOrNull { it.id == assistantId }
    if (assistant == null && device.online) return UnavailableWorkspace(onBack)
    val context = LocalContext.current.applicationContext
    val workspace = remember(fleet, sshId, serverId, assistantId) { HostedWorkspace(fleet, sshId, serverId, assistantId, context) }
    key(workspace) {
        var activeTab by remember { mutableStateOf(WorkspaceTab.FILES) }
        var dir by remember { mutableStateOf("") }
        var refreshMemory by remember { mutableIntStateOf(0) }
        var memoryQuery by remember { mutableStateOf("") }
        var progress by remember { mutableStateOf<Pair<Long, Long>?>(null) }
        var refreshing by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        var pendingImport by remember { mutableStateOf(workspace.pendingImport.read()) }
        var receipt by remember { mutableStateOf<HostWorkspaceReply?>(null) }
        var checkingImport by remember { mutableStateOf(false) }
        var stopChecking by remember { mutableStateOf(false) }
        var importRefresh by remember { mutableIntStateOf(0) }
        fun checkImport(retry: Boolean) {
            val pending = pendingImport ?: return
            if (checkingImport) return
            checkingImport = true
            scope.launch {
                try {
                    receipt = handled(null) { workspace.resolveImport(pending, retry) }
                    if (receipt?.importState == WorkspaceImportState.COMPLETE) importRefresh++
                } finally {
                    pendingImport = workspace.pendingImport.read()
                    checkingImport = false
                }
            }
        }
        if (stopChecking) AlertDialog(
            onDismissRequest = { stopChecking = false },
            title = { Text(stringResource(R.string.hosted_workspace_end_check)) },
            text = { Text(stringResource(R.string.hosted_workspace_end_check_note)) },
            confirmButton = { TextButton(onClick = {
                val pending = pendingImport
                stopChecking = false
                if (pending != null) scope.launch {
                    handled(Unit) { workspace.pendingImport.forget(pending) }
                    pendingImport = workspace.pendingImport.read()
                    receipt = null
                }
            }) { Text(stringResource(R.string.hosted_workspace_end_check)) } },
            dismissButton = { TextButton(onClick = { stopChecking = false }) { Text(stringResource(R.string.hosted_workspace_keep_checking)) } },
        )
        val notice = when {
            device.outdated -> stringResource(R.string.hosted_workspace_upgrade)
            refreshing -> stringResource(R.string.hosted_workspace_refreshing)
            !device.online -> stringResource(R.string.hosted_workspace_offline)
            assistant?.active != null -> stringResource(R.string.hosted_workspace_busy)
            else -> null
        }
        val memory by produceState<Result<List<MemoryDocEntity>>?>(null, activeTab, refreshMemory, notice, memoryQuery) {
            value = null
            if (activeTab == WorkspaceTab.MEMORIES && notice == null) {
                try {
                    if (memoryQuery.isNotEmpty()) kotlinx.coroutines.delay(250)
                    value = Result.success(workspace.memories(memoryQuery))
                }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { value = Result.failure(e) }
            }
        }
        val percentage = progress?.let { (copied, total) ->
            if (total > 0) stringResource(R.string.hosted_workspace_upload_progress, (copied * 100 / total).toInt())
            else stringResource(R.string.hosted_workspace_upload_preparing)
        }
        WorkspaceContent(
            activeTab, { activeTab = it }, dir, { dir = it }, assistant?.name ?: device.name,
            memories = memory?.getOrNull(), memoryReadFailed = memory?.isFailure == true,
            retryMemories = { refreshMemory++ },
            listEntries = { workspace.list(it) }, searchFiles = { workspace.search(it) },
            readFile = { path -> handled(null) { workspace.read(path) } },
            saveFile = { path, text, original -> handled(false) { workspace.save(path, text, original); true } },
            createDirectory = { handled(false) { workspace.command(HostWorkspaceRequest(WorkspaceAction.MKDIR, it)); true } },
            renameEntry = { item, target -> handled(false) {
                workspace.command(HostWorkspaceRequest(WorkspaceAction.MOVE, item.path, target = target, revision = item.remoteVersion)); true
            } },
            importFile = { parent, name, uri ->
                progress = 0L to 0L
                receipt = null
                try {
                    val result = handled(null) { workspace.import(parent, name, uri) { done, total -> progress = done to total } }
                    receipt = result
                    when (result?.importState) {
                        WorkspaceImportState.COMPLETE -> WorkspacePickerImportResult.COMPLETE
                        WorkspaceImportState.FAILED -> WorkspacePickerImportResult.FAILED
                        else -> if (workspace.pendingImport.read() == null) WorkspacePickerImportResult.FAILED else WorkspacePickerImportResult.PENDING
                    }
                } finally {
                    pendingImport = workspace.pendingImport.read()
                    progress = null
                }
            },
            stageFile = workspace::stage,
            deleteEntry = { item -> handled(false) {
                workspace.command(HostWorkspaceRequest(WorkspaceAction.DELETE, item.path, revision = item.remoteVersion)); true
            } },
            saveMemory = { path, text, original -> handled(false) {
                workspace.memory(HostPrivateMemoryRequest(HostPrivateMemoryOperation.SAVE, path = path, original = original, content = text))
                refreshMemory++; true
            } },
            deleteMemory = { doc -> handled(false) {
                workspace.memory(HostPrivateMemoryRequest(HostPrivateMemoryOperation.DELETE, path = doc.path, original = doc.body))
                refreshMemory++; true
            } },
            onQuoteToChat = onQuoteToChat, onAttachToChat = onAttachToChat, onBack = onBack,
            connectionNotice = notice, transferNotice = percentage,
            externalRefresh = importRefresh, importBlocked = pendingImport != null,
            importStatusContent = if (pendingImport == null && receipt == null) null else ({
                val current = receipt
                Column {
                    Text(when {
                        checkingImport -> stringResource(R.string.hosted_workspace_checking_import)
                        current?.importState == WorkspaceImportState.COMPLETE -> stringResource(R.string.hosted_workspace_import_complete, current.imported.orEmpty())
                        current?.importState == WorkspaceImportState.FAILED -> stringResource(R.string.workspace_import_failed)
                        current?.importState == WorkspaceImportState.NOT_RECORDED -> stringResource(R.string.hosted_workspace_import_not_recorded)
                        current?.importState == WorkspaceImportState.UNCONFIRMED -> stringResource(R.string.hosted_workspace_import_unconfirmed)
                        else -> stringResource(R.string.hosted_workspace_import_unknown)
                    })
                    if (pendingImport != null) {
                        TextButton(enabled = device.online && !device.outdated && !checkingImport, onClick = { checkImport(false) }) {
                            Text(stringResource(R.string.hosted_workspace_check_import))
                        }
                        if (current?.importState == WorkspaceImportState.NOT_RECORDED) {
                            TextButton(enabled = notice == null && !checkingImport, onClick = { checkImport(true) }) {
                                Text(stringResource(R.string.hosted_workspace_retry_same_import))
                            }
                        }
                        if (current?.importState == WorkspaceImportState.NOT_RECORDED || current?.importState == WorkspaceImportState.UNCONFIRMED) {
                            TextButton(enabled = !checkingImport, onClick = { stopChecking = true }) {
                                Text(stringResource(R.string.hosted_workspace_end_check))
                            }
                        }
                    }
                }
            }),
            openMemory = { path -> handled(null) {
                workspace.memory(HostPrivateMemoryRequest(HostPrivateMemoryOperation.OPEN, path = path)).document
            } },
            onMemorySearch = { memoryQuery = it },
            retryConnection = if (device.outdated || refreshing) null else ({
                refreshing = true
                scope.launch {
                    try { handled(Unit) { fleet.refresh(sshId); Unit } }
                    finally { refreshing = false }
                }
            }),
        )
    }
}

private class HostedWorkspace(
    private val fleet: HostFleet, private val sshId: String, private val serverId: String, private val owner: String,
    private val app: Context,
) {
    private suspend fun request(command: HostWorkspaceRequest, run: String = "", uploads: List<HostAttachmentRef> = emptyList()): HostReply {
        val action = if (command.op.writes) HOST_WORKSPACE_WRITE else HOST_WORKSPACE_READ
        val reply = fleet.request(sshId, HostRequest(action, serverId = serverId, assistantId = owner,
            runId = run, workspace = command, attachments = uploads))
        if (!reply.ok || reply.serverId != serverId) throw IOException("Workspace operation unavailable")
        return reply
    }

    suspend fun command(command: HostWorkspaceRequest): HostWorkspaceReply =
        request(command).workspace ?: throw IOException("Workspace reply unavailable")

    private fun HostWorkspaceReply.listing() = WorkspaceListing(entries.map {
        WorkspaceEntry(it.path, it.directory, it.size, it.deletable, remoteVersion = it.revision)
    }, truncated)

    suspend fun list(dir: String) = command(HostWorkspaceRequest(WorkspaceAction.LIST, dir)).listing()
    suspend fun search(query: String) = command(HostWorkspaceRequest(WorkspaceAction.SEARCH, query = query)).listing()
    suspend fun read(path: String): String =
        command(HostWorkspaceRequest(WorkspaceAction.TEXT, path)).text ?: throw IOException()

    suspend fun save(path: String, text: String, original: String?) =
        command(HostWorkspaceRequest(WorkspaceAction.SAVE, path, text = text, original = original))

    suspend fun memory(input: HostPrivateMemoryRequest): HostPrivateMemoryReply {
        val write = input.operation == HostPrivateMemoryOperation.SAVE || input.operation == HostPrivateMemoryOperation.DELETE
        val reply = fleet.request(sshId, HostRequest(if (write) HOST_PRIVATE_MEMORY_WRITE else HOST_PRIVATE_MEMORY_READ,
            serverId = serverId, assistantId = owner, privateMemory = input))
        if (!reply.ok || reply.serverId != serverId) throw IOException()
        return reply.privateMemory ?: throw IOException()
    }

    suspend fun memories(query: String): List<MemoryDocEntity> = buildList {
        var after: String? = null
        do {
            val page = memory(HostPrivateMemoryRequest(HostPrivateMemoryOperation.LIST, afterPath = after, query = query))
            for (entry in page.entries) {
                add(MemoryDocEntity(path = entry.path, title = entry.title, body = entry.preview, updatedAt = 0, scope = owner))
            }
            val next = page.next
            if (next != null && (after?.let { next <= it } == true || !hostedMemoryPath(next))) throw IOException()
            after = next
        } while (after != null)
    }

    suspend fun stage(entry: WorkspaceEntry) = FileDelivery.stage(app, entry.name) { output ->
        HostFileRequest().copyTo(output, expectedSize = entry.size) { cursor ->
            val cmd = HostWorkspaceRequest(WorkspaceAction.DOWNLOAD, entry.path, revision = entry.remoteVersion, offset = cursor.offset)
            request(cmd).file ?: throw IOException()
        }
    }

    val pendingImport = HostedWorkspacePendingImport(app, serverId, owner)

    suspend fun resolveImport(original: HostRequest, retry: Boolean): HostWorkspaceReply {
        pendingImport.validate(original)
        val result = if (retry) request(checkNotNull(original.workspace), original.runId, original.attachments)
        else request(HostWorkspaceRequest(WorkspaceAction.IMPORT_STATUS), original.runId)
        val receipt = result.workspace ?: throw IOException()
        val state = receipt.importState ?: throw IOException()
        if (state == WorkspaceImportState.COMPLETE && receipt.imported.isNullOrEmpty()) throw IOException()
        if (state == WorkspaceImportState.COMPLETE || state == WorkspaceImportState.FAILED) pendingImport.forget(original)
        return receipt
    }

    suspend fun import(dir: String, name: String, uri: Uri, progress: (Long, Long) -> Unit): HostWorkspaceReply {
        check(pendingImport.read() == null)
        val run = UUID.randomUUID().toString()
        val temporary = withContext(Dispatchers.IO) { File.createTempFile("host-workspace-", ".part", app.cacheDir) }
        try {
            val item = withContext(Dispatchers.IO) {
                require(uri.scheme == "content")
                val mime = app.contentResolver.getType(uri) ?: "application/octet-stream"
                val size = (app.contentResolver.openInputStream(uri) ?: throw IOException()).use { input ->
                    temporary.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n == 0 || total + n > MessageAttachment.MAX_BYTES) throw IOException()
                            output.write(buffer, 0, n)
                            total += n
                        }
                        total
                    }
                }
                MessageAttachment(name = name, mimeType = mime, localPath = temporary.path, sizeBytes = size,
                    kind = if (mime.startsWith("image/")) AttachmentKind.IMAGE else AttachmentKind.BINARY)
            }
            val command = HostWorkspaceRequest(WorkspaceAction.IMPORT, dir, target = if (item.sizeBytes == 0L) hostAttachmentName(name) else "")
            val references = if (item.sizeBytes == 0L) emptyList()
                else fleet.uploadAttachments(sshId, serverId, owner, run, listOf(item), progress)
            val original = HostRequest(HOST_WORKSPACE_WRITE, serverId = serverId, assistantId = owner,
                runId = run, workspace = command, attachments = references)
            pendingImport.remember(original)
            return resolveImport(original, retry = true)
        } finally {
            // File IO must still happen if leaving the page cancelled the operation.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { temporary.delete() }
        }
    }
}

private inline fun <T> handled(fallback: T, block: () -> T): T = try { block() }
catch (e: CancellationException) { throw e }
catch (_: Exception) { fallback }
