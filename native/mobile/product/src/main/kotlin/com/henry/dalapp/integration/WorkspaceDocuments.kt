package com.henry.dalapp.integration

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.henry.dalapp.mobile.PhoneHome
import kotlinx.serialization.json.*

internal fun PhoneHome.systemDocuments(op: String, fields: JsonObjectBuilder.() -> Unit = {}) =
    command("system_documents") {
        putJsonObject("operation") {
            put("op", op)
            fields()
        }
    }

internal fun PhoneHome.activeWorkspaceGrant() =
    systemDocuments("current").takeUnless { it == JsonNull }?.jsonObject

internal fun PhoneHome.documentChunk(id: String, offset: Long, size: Int) =
    checkNotNull(readDocument(buildJsonObject {
        put("source", "system")
        put("id", id)
        put("offset", offset)
        put("size", size)
    }))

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
