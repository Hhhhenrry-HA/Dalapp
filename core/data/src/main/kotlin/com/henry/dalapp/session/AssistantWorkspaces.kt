package com.henry.dalapp.session

import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import com.henry.dalapp.env.RemoteTarget
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.env.SshRemoteWorkspace
import com.henry.dalapp.env.TurnWorkspaces
import com.henry.dalapp.env.WorkspaceEndpoint
import com.henry.dalapp.storage.DalappRepository
import java.io.Closeable

internal fun List<SshEnvironmentConfig>.statusForSelection(id: String?, phone: EnvironmentStatus): EnvironmentStatus {
    if (id == null) return phone
    val ssh = firstOrNull { it.id == id }
        ?: return EnvironmentStatus(id, "SSH 工作区不可用", EnvironmentKind.SSH_REMOTE, "", ready = false)
    val address = "${ssh.username}@${ssh.host}:${ssh.port}"
    return EnvironmentStatus(id, ssh.name, EnvironmentKind.SSH_REMOTE, ssh.remoteRootDir.ifBlank { address },
        ready = ssh.assistantAllowed, detail = address)
}

/** This turn owns its SSH connections. Manual browsing, the terminal and estimates never borrow them. */
class AssistantWorkspaces internal constructor(
    private val repo: DalappRepository,
    phone: com.henry.dalapp.env.WorkspacePort,
    private val assistantId: String,
    selectedId: String?,
    configurations: List<SshEnvironmentConfig>,
) : Closeable {
    private val connections = mutableMapOf<String, SshRemoteWorkspace>()
    private var closed = false
    val authorizedServers = configurations.filter { it.allowsAssistant(assistantId) }.sortedBy { it.id }
    val selectedStatus = authorizedServers.statusForSelection(selectedId, phone.status)
    val sshConfig = authorizedServers.firstOrNull { it.id == selectedId }
    val tools = TurnWorkspaces(
        phone,
        if (selectedId == null) LOCAL_WORKSPACE_ID else sshConfig?.id,
        authorizedServers.map { config ->
            val root = config.remoteRootDir.ifBlank { "~" }
            val label = "SSH · ${config.name} · ${config.username}@${config.host}:${config.port} · $root"
            RemoteTarget(config.id, config.name, label) { open(config) }
        },
    )

    // The runner prepares one tool at a time. Recheck against storage, not the UI's asynchronous
    // projection: an unused server may have been revoked, edited or deleted since the prompt.
    private suspend fun open(config: SshEnvironmentConfig): WorkspaceEndpoint? {
        check(!closed)
        connections[config.id]?.let { return WorkspaceEndpoint(it, it) }
        val fileMutex = repo.reserveAssistantSsh(config, assistantId) ?: return null
        try {
            val ssh = SshRemoteWorkspace(config, fileMutex = fileMutex)
            connections[config.id] = ssh
            return WorkspaceEndpoint(ssh, ssh)
        } catch (error: Throwable) {
            repo.releaseAssistantSsh(config.id)
            throw error
        }
    }

    override fun close() {
        closed = true
        for ((id, connection) in connections) {
            connection.close()
            repo.releaseAssistantSsh(id)
        }
        connections.clear()
    }
}
