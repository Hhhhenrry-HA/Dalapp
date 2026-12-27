package com.henry.dalapp.server

import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.ProjectCommands
import com.henry.dalapp.env.ProjectFileHost
import com.henry.dalapp.env.ProjectOp
import com.henry.dalapp.env.RemoteTarget
import com.henry.dalapp.env.WorkspaceEndpoint
import com.henry.dalapp.host.HostProject
import com.henry.dalapp.host.HostProjectActions
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.UUID

/**
 * Project workspaces on this host: real folders the owner registered, each usable by the assistants
 * listed on it. Files and commands run in the folder itself. Removing a record never touches the folder.
 * Resident assistants use a folder directly; assistants on the paired phone send one primitive per call.
 */
internal class ServerProjects(private val store: ServerStore, scope: CoroutineScope, private val commands: ServerCommands) {
    private val links get() = serverPlatform.workspace.fileLinks
    private val phoneCommands = ProjectCommands(scope)

    @Synchronized fun revokePhone() { phoneCommands.revoke { false } }

    @Synchronized fun request(req: HostRequest): HostReply {
        val project = req.project
        if ((req.action == HostProjectActions.LIST) != (project == null)) return ServerEngine.error("INVALID")
        when (req.action) {
            HostProjectActions.SAVE -> save(checkNotNull(project))?.let { return ServerEngine.error(it) }
            HostProjectActions.REMOVE -> {
                val current = store.project(checkNotNull(project).id)
                // A retried removal finds nothing to remove; the folder was never involved.
                if (current != null && !store.removeProject(current.id, project.revision)) return ServerEngine.error("STALE")
            }
        }
        val all = store.projects()
        if (req.action != HostProjectActions.LIST) {
            val granted = all.flatMap { p -> p.phoneAssistants.map { caller(p.id, it) } }.toSet()
            phoneCommands.revoke { it in granted }
        }
        return HostReply(true, projects = all)
    }

    /** Returns an error code, or null once saved. */
    private fun save(project: HostProject): String? {
        val name = project.name.trim()
        if (name.length > HostProject.MAX_NAME || name.any { it.isISOControl() }) return "INVALID"
        val assistants = project.assistants.distinct().sorted()
        val live = store.assistants().map { it.id }.toSet()
        if (!assistants.all { it in live }) return "STALE"
        val phone = project.phoneAssistants.distinct().sorted()
        if (phone.size > HostProject.MAX_PHONE_ASSISTANTS || !phone.all(::validUuid)) return "INVALID"
        val tools = toolDirs(project.toolDirs) ?: return "INVALID"
        if (project.id.isEmpty()) {
            if (project.revision != 0L || project.path.length > HostProject.MAX_PATH) return "INVALID"
            val all = store.projects()
            if (all.size >= HostProject.MAX_PROJECTS) return HostProjectActions.FULL
            val root = resolve(project.path) ?: return HostProjectActions.MISSING
            if (root.parent == null || overlaps(root, store.root.toRealPath())) return HostProjectActions.RESERVED
            if (all.any { it.path == root.toString() }) return HostProjectActions.DUPLICATE
            val label = name.ifEmpty { root.fileName.toString().take(HostProject.MAX_NAME) }
            store.saveProject(null, HostProject(UUID.randomUUID().toString(), label, root.toString(), assistants, phone, 1, tools))
            return null
        }
        if (name.isEmpty()) return "INVALID"
        val current = store.project(project.id) ?: return "NOT_FOUND"
        if (project.path != current.path) return "INVALID"
        if (project.revision != current.revision) return "STALE"
        val next = current.copy(name = name, assistants = assistants, phoneAssistants = phone, revision = current.revision + 1,
            toolDirs = tools)
        return if (store.saveProject(current, next)) null else "STALE"
    }

    /**
     * Each tool folder must exist now; it is stored as its real location, in the owner's order.
     * Null rejects the whole list. The search-path separator cannot appear inside one entry.
     */
    private fun toolDirs(input: List<String>): List<String>? {
        if (input.size > HostProject.MAX_TOOL_DIRS) return null
        val dirs = input.map { dir ->
            if (dir.length > HostProject.MAX_PATH || File.pathSeparatorChar in dir || dir.any { it.isISOControl() }) return null
            resolve(dir)?.toString() ?: return null
        }
        return dirs.takeIf { it.distinct().size == it.size }
    }

    /** The registered path is the folder's real location, checked with the same rules as every file operation. */
    private fun resolve(input: String): Path? = try {
        val raw = Path.of(input.trim())
        if (!raw.isAbsolute) null else raw.toRealPath().takeIf { real ->
            links.withDirectory(real) { links.attributes(real).isDirectory }
        }
    } catch (_: InvalidPathException) { null } catch (_: IOException) { null }

    private fun overlaps(a: Path, b: Path) = a.startsWith(b) || b.startsWith(a)

    /** A link swapped in after registration does not name the registered folder. */
    private fun registered(path: String): Path? {
        val root = Path.of(path)
        return try { root.takeIf { it.toRealPath() == it } } catch (_: IOException) { null }
    }

    /** Lazy: building a turn's tool list never touches the folders. */
    fun targets(owner: String): List<RemoteTarget> =
        store.projects().filter { owner in it.assistants }.map { project ->
            RemoteTarget(project.id, project.name, kind = EnvironmentKind.PROJECT_WORKSPACE,
                current = { store.projectGranted(project.id, owner, project.path) }) {
                val root = registered(project.path) ?: return@RemoteTarget null
                val status = EnvironmentStatus(project.id, project.name, EnvironmentKind.PROJECT_WORKSPACE, project.path, true)
                WorkspaceEndpoint(LocalDirectoryWorkspace(root.toFile(), status, links),
                    commands.shell.open(root, project.toolDirs.map(Path::of)))
            }
        }

    /**
     * One primitive for a phone assistant. The grant is checked on every file call and command start;
     * polling and stopping stay bound to the command's own project and assistant.
     */
    suspend fun call(req: HostRequest): HostReply {
        val call = checkNotNull(req.projectCall)
        if (!validUuid(req.assistantId) || !validUuid(call.project)) return ServerEngine.error("INVALID")
        val caller = caller(call.project, req.assistantId)
        val result = when (call.op) {
            ProjectOp.POLL -> phoneCommands.poll(caller, call.execId)
            ProjectOp.STOP -> phoneCommands.stop(caller, call.execId)
            else -> {
                val path = store.phoneProjectPath(call.project, req.assistantId) ?: return ServerEngine.error("FORBIDDEN")
                val root = registered(path) ?: return ServerEngine.error("FILE_UNAVAILABLE")
                if (call.op != ProjectOp.EXEC) ProjectFileHost(root, links).execute(call)
                else {
                    val started = phoneCommands.start(caller, call) {
                        commands.shell.open(root, store.project(call.project)?.toolDirs.orEmpty().map(Path::of))
                    }
                    // A revocation that landed between the check and the start still ends the command.
                    if (store.phoneProjectPath(call.project, req.assistantId) == path) started
                    else phoneCommands.stop(caller, call.execId)
                }
            }
        }
        return HostReply(true, projectResult = result)
    }

    private fun caller(project: String, assistant: String) = "$project/$assistant"
}
