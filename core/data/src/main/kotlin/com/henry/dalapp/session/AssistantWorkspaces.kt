package com.henry.dalapp.session

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.env.CommandSession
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
    /** Granted folders on paired hosts. Each target owns its own lazy connection and grant check. */
    projects: List<RemoteTarget>,
) : Closeable {
    private val connections = mutableMapOf<String, SshRemoteWorkspace>()
    private var closed = false
    val authorizedServers = configurations.filter { it.allowsAssistant(assistantId) }.sortedBy { it.id }
    val selectedStatus = authorizedServers.statusForSelection(selectedId, phone.status)
    val sshConfig = authorizedServers.firstOrNull { it.id == selectedId }
    private val commandSession = CommandSession()
    val tools = TurnWorkspaces(
        phone,
        if (selectedId == null) LOCAL_WORKSPACE_ID else sshConfig?.id,
        authorizedServers.map { config ->
            val root = config.remoteRootDir.ifBlank { "~" }
            val label = "SSH · ${config.name} · ${config.username}@${config.host}:${config.port} · $root"
            RemoteTarget(config.id, config.name, label) { open(config) }
        } + projects,
        commandSession,
    )

    suspend fun parkTask(runId: String, history: List<AgentMessage>) =
        repo.parkTask(runId, history, commandSession)

    suspend fun resumeTaskQuestion(runId: String, cursor: String) =
        repo.resumeTaskQuestion(runId, cursor, commandSession)

    // TurnWorkspaces serializes opens per target, not across targets. Do not hold the map lock
    // while checking the persisted grant or constructing an endpoint.
    private suspend fun open(config: SshEnvironmentConfig): WorkspaceEndpoint? {
        synchronized(connections) {
            check(!closed)
            connections[config.id]?.let { return WorkspaceEndpoint(it, it) }
        }
        val fileMutex = repo.reserveAssistantSsh(config, assistantId) ?: return null
        var installed = false
        var opened: SshRemoteWorkspace? = null
        try {
            val ssh = SshRemoteWorkspace(config, fileMutex = fileMutex)
            opened = ssh
            return synchronized(connections) {
                check(!closed)
                val existing = connections[config.id]
                if (existing != null) WorkspaceEndpoint(existing, existing) else {
                    connections[config.id] = ssh
                    installed = true
                    WorkspaceEndpoint(ssh, ssh)
                }
            }
        } finally {
            if (!installed) try { opened?.close() } finally { repo.releaseAssistantSsh(config.id) }
        }
    }

    override fun close() {
        val owned = synchronized(connections) {
            if (closed) return
            closed = true
            connections.toMap().also { connections.clear() }
        }
        var failure: Exception? = null
        fun release(action: () -> Unit) {
            try { action() } catch (error: Exception) {
                val first = failure
                if (first == null) failure = error else first.addSuppressed(error)
            }
        }
        release { commandSession.close() }
        for ((id, connection) in owned) {
            release { connection.close() }
            release { repo.releaseAssistantSsh(id) }
        }
        failure?.let { throw it }
    }
}
