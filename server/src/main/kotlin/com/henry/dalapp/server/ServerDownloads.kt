package com.henry.dalapp.server

import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.workspaceDeliveries
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostWorkspaceRequest
import com.henry.dalapp.host.WorkspaceAction
import java.io.IOException

/** Receipt authorization is narrower than authenticated workspace browsing; both use the same byte reader. */
internal fun ServerStore.download(owner: String, request: HostFileRequest): HostReply {
    val missing = ServerEngine.error("FILE_UNAVAILABLE")
    if (request.handoff != null || request.groupRunId.isNotEmpty() ||
        request.taskRunId.isNotEmpty() && (!validUuid(request.taskRunId) ||
            runState(owner, request.taskRunId)?.taskId.isNullOrEmpty())) return missing
    val receipt = message(owner, request.receiptId, request.taskRunId) ?: return missing
    val output = workspaceDeliveries(receipt, EnvironmentKind.SERVER_WORKSPACE)
        .getOrNull(request.index) ?: return missing
    val workspace = try { files.workspaceBrowser(owner) }
    catch (_: IOException) { return missing }
    catch (_: IllegalStateException) { return missing }
    val reply = workspace.execute(HostWorkspaceRequest(WorkspaceAction.DOWNLOAD, output.path, offset = request.offset),
        expectedDigest = output.digest)
    return if (reply.ok || reply.error == "FILE_LIMIT") reply else missing
}
