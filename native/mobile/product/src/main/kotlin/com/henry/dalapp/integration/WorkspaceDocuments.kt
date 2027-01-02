package com.henry.dalapp.integration

import com.henry.dalapp.contract.resident.*

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.henry.dalapp.mobile.PhoneHome
import kotlinx.serialization.json.*

internal fun PhoneHome.systemDocuments(action: WireDocumentAction) =
    command(Command.SystemDocuments(action))

internal fun PhoneHome.activeWorkspaceGrant() =
    systemDocuments(WireDocumentAction.Current).takeUnless { it == JsonNull }?.let(WireDocumentShare::read)

internal fun PhoneHome.documentChunk(id: String, offset: Long, size: Int) =
    checkNotNull(readDocument(WireWorkspaceRead.System(id, offset.toULong(), size)))

// Rust has already committed the change. A system refresh failure must not
// offer another grant, repeat a contact deletion or resurrect a withdrawn ID.
internal fun Context.notifyWorkspaceRoots(revoked: Boolean): Boolean {
    val authority = "${packageName}.workspace.documents"
    var refreshed = true
    if (revoked) {
        val base = Uri.Builder().scheme("content").authority(authority).build()
        try {
            revokeUriPermission(base, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: RuntimeException) { refreshed = false }
    }
    try {
        contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority), null, 0)
    } catch (_: RuntimeException) { refreshed = false }
    return refreshed
}
