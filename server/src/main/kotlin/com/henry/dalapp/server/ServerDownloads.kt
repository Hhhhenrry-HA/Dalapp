package com.henry.dalapp.server

import com.henry.dalapp.env.serverWorkspaceOutputs
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostWorkspaceRequest
import com.henry.dalapp.host.WorkspaceAction
import java.io.IOException

/** Receipt authorization is narrower than authenticated workspace browsing; both use the same byte reader. */
internal fun ServerStore.download(owner: String, request: HostFileRequest): HostReply {
    val missing = ServerEngine.error("FILE_UNAVAILABLE")
    if (request.taskRunId.isNotEmpty() && !validUuid(request.taskRunId)) return missing
    val receipt = message(owner, request.receiptId, request.taskRunId) ?: return missing
    val path = serverWorkspaceOutputs(receipt).getOrNull(request.index) ?: return missing
    val root = try { files.directory(owner, "workspace") }
    catch (_: IOException) { return missing }
    catch (_: IllegalStateException) { return missing }
    val reply = ServerWorkspace(root).execute(HostWorkspaceRequest(WorkspaceAction.DOWNLOAD, path, offset = request.offset))
    return if (reply.ok || reply.error == "FILE_LIMIT") reply else missing
}
