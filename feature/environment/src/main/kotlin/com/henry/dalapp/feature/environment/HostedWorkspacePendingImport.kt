package com.henry.dalapp.feature.environment

import android.content.Context
import com.henry.dalapp.host.HOST_WORKSPACE_WRITE
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.WorkspaceAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The recorded request carries only IDs, destination and upload descriptions; it never stores a URI, bytes or credentials. */
internal class HostedWorkspacePendingImport(context: Context, private val server: String, private val owner: String) {
    private val prefs = context.getSharedPreferences("hosted_workspace_imports", Context.MODE_PRIVATE)
    private val key = "$server:$owner"

    fun read(): HostRequest? = prefs.getString(key, null)?.let { encoded ->
        HostWire.json.decodeFromString<HostRequest>(encoded).also(::validate)
    }

    suspend fun remember(request: HostRequest) = withContext(Dispatchers.IO) {
        validate(request)
        synchronized(prefs) {
            check(read() == null)
            check(prefs.edit().putString(key, HostWire.json.encodeToString(request)).commit())
        }
    }

    suspend fun forget(request: HostRequest) = withContext(Dispatchers.IO) {
        synchronized(prefs) {
            if (read() == request) check(prefs.edit().remove(key).commit())
            Unit
        }
    }

    fun validate(request: HostRequest) {
        check(request.serverId == server && request.assistantId == owner && request.token.isEmpty() &&
            request.action == HOST_WORKSPACE_WRITE && request.workspace?.op == WorkspaceAction.IMPORT && request.runId.isNotEmpty())
    }
}
