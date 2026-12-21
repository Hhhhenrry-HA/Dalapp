package com.henry.dalapp.integration

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.model.WorkspacePath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

internal data class WorkspaceGrant(
    val token: String,
    val owner: String,
    val placement: List<String>,
    val rootKey: WorkspaceDiskKey,
) {
    fun documentId(parts: List<String>) = if (parts.isEmpty()) token else "$token/${parts.joinToString("/")}"

    fun partsOf(documentId: String): List<String> {
        if (documentId == token) return emptyList()
        if (!documentId.startsWith("$token/") || documentId.length == token.length + 1) missingDocument()
        return workspaceDocumentParts(documentId.substring(token.length + 1)) ?: missingDocument()
    }

    fun encode() = listOf(token, owner, placement.joinToString("/"), rootKey.device, rootKey.inode).joinToString("\n")

    companion object {
        fun decode(raw: String?): WorkspaceGrant? {
            val fields = raw?.split('\n') ?: return null
            if (fields.size != 5) return null
            val (token, owner, path, device, inode) = fields
            if (runCatching { UUID.fromString(token).toString() }.getOrNull() != token || owner.isBlank()) return null
            val placement = WorkspacePath.segments(path) ?: return null
            return WorkspaceGrant(token, owner, placement,
                WorkspaceDiskKey(device.toLongOrNull() ?: return null, inode.toLongOrNull() ?: return null))
        }
    }
}

internal class WorkspaceAccess internal constructor(private val app: Context) {
    val authority = "${app.packageName}.workspace.documents"
    private val prefs = app.getSharedPreferences("workspace_documents", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(WorkspaceGrant.decode(prefs.getString(GRANT, null)))
    private var withdrawalPending = false
    val grant = state.asStateFlow()

    /** Read leases never return an underlying descriptor to another app, and serialize with revocation. */
    fun <T> read(token: String? = null, block: (WorkspaceGrant, WorkspaceDisk.Root) -> T): T = withCurrentRoot(
        token,
        open = { grant, read -> WorkspaceDisk(app.filesDir, grant.placement).atRoot(read) },
        key = { it.key },
        block = block,
    )

    @Synchronized
    internal fun <R, T> withCurrentRoot(
        token: String?,
        open: (WorkspaceGrant, (R) -> T) -> T,
        key: (R) -> WorkspaceDiskKey,
        block: (WorkspaceGrant, R) -> T,
    ): T {
        if (withdrawalPending) missingDocument()
        val current = state.value ?: missingDocument()
        if (token != null && token != current.token) missingDocument()
        var reachedRoot = false
        try {
            return open(current) { root ->
                reachedRoot = true
                if (current.rootKey != key(root)) invalidate(current)
                block(current, root)
            }
        } catch (e: ErrnoException) {
            // A missing child is not evidence that the authorized directory changed.
            if (!reachedRoot && e.errno in missingRootErrors) invalidate(current)
            throw e
        }
    }

    fun refresh() {
        try { read { _, _ -> Unit } }
        catch (_: FileNotFoundException) { /* No accessible grant. */ }
    }

    @Synchronized
    fun revokeOwners(owners: Set<String>) {
        state.value?.takeIf { it.owner in owners }?.let { revoke(it.token) }
    }

    private fun invalidate(current: WorkspaceGrant): Nothing {
        revoke(current.token)
        missingDocument()
    }

    @Synchronized
    fun enable(owner: String, workspace: LocalDirectoryWorkspace) {
        check(state.value == null && workspace.status.kind == EnvironmentKind.LOCAL_WORKSPACE)
        val base = app.filesDir.absoluteFile.toPath()
        val target = File(workspace.status.rootPath).absoluteFile.toPath()
        check(target.startsWith(base) && target != base)
        val placement = checkNotNull(WorkspacePath.segments(base.relativize(target).joinToString("/")))
        val next = WorkspaceDisk(app.filesDir, placement).atRoot { root ->
            WorkspaceGrant(UUID.randomUUID().toString(), owner, placement, root.key)
        }
        // The installed app's consent is persisted; it is not part of Dalapp's backup payload.
        if (!prefs.edit().putString(GRANT, next.encode()).commit()) throw IOException("Cannot save workspace grant")
        state.value = next
        notifyRoots()
    }

    @Synchronized
    fun revoke(expectedToken: String) {
        if (state.value?.token != expectedToken) return
        // Immediately stop serving requests, even if saving the withdrawal fails. In that case keep
        // the setting visible so the user can retry, but do not restore access in this process.
        withdrawalPending = true
        if (!prefs.edit().remove(GRANT).commit()) {
            notifyRoots()
            throw IOException("Cannot save workspace withdrawal")
        }
        state.value = null
        withdrawalPending = false
        // This authority only serves workspace documents. Invalidate tree and individual URI grants.
        val base = Uri.Builder().scheme("content").authority(authority).build()
        try { app.revokeUriPermission(base, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        catch (_: RuntimeException) { Log.w(TAG, "Unable to remove Android URI grants; document tokens invalidated") }
        notifyRoots()
    }

    private fun notifyRoots() {
        try { app.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority), null) }
        catch (_: RuntimeException) { Log.w(TAG, "Unable to refresh workspace roots") }
    }

    companion object {
        private const val GRANT = "grant"
        private const val TAG = "WorkspaceAccess"
        private val missingRootErrors = setOf(OsConstants.ENOENT, OsConstants.ENOTDIR, OsConstants.ELOOP)
        @Volatile private var instance: WorkspaceAccess? = null

        fun of(context: Context): WorkspaceAccess = instance ?: synchronized(this) {
            instance ?: WorkspaceAccess(context.applicationContext).also { instance = it }
        }
    }
}
