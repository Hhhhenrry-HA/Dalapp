package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolWorkspace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap

const val LOCAL_WORKSPACE_ID = "local"

/** A file and command endpoint must always refer to the same device. */
class WorkspaceEndpoint(val workspace: WorkspacePort, val shell: ShellExecutionPort)

/** Opening is lazy: listing the tool schema or computing a context estimate never connects. */
class RemoteTarget(
    val id: String,
    val name: String,
    /** Optional local-only connection details. Not added to the model catalog or receipts. */
    val approvalLabel: String? = null,
    val open: suspend () -> WorkspaceEndpoint?,
)

/** Immutable choice of default and visible targets for one turn. Null means no implicit target. */
class TurnWorkspaces(
    private val phone: WorkspacePort,
    private val defaultId: String?,
    remotes: List<RemoteTarget>,
    private val commands: CommandSession = CommandSession(),
) {
    private val targets = remotes.sortedBy { it.id }.associateBy { it.id }
    private val names = buildMap {
        put(LOCAL_WORKSPACE_ID, phone.status.name)
        val duplicates = targets.values.groupingBy { it.name }.eachCount()
        for ((id, target) in targets) {
            val suffix = if (duplicates.getValue(target.name) > 1) " · $id" else ""
            put(id, "SSH · ${target.name}$suffix")
        }
    }

    init {
        require(phone.status.kind == EnvironmentKind.LOCAL_WORKSPACE && phone.status.id == LOCAL_WORKSPACE_ID)
        require(targets.size == remotes.size && targets.keys.none { it.isBlank() || it == LOCAL_WORKSPACE_ID })
        require(defaultId == null || defaultId in names)
    }

    private val home = RunFiles(phone.files)

    fun phoneTransform() = WorkspaceTransform(home)

    internal fun homeTools(attachments: com.henry.dalapp.agent.TurnAttachmentTool?, preview: SlidePreview?, groupFile: GroupFileSnapshot?) =
        WorkProductTools(phone, commands, attachments, preview, home, groupFile).tools()

    fun publicTarget(id: String? = null): ToolWorkspace? = (id ?: defaultId)?.let { key ->
        names[key]?.let { ToolWorkspace(key, it) }
    }

    val description: String = buildJsonObject {
        put("defaultWorkspace", defaultId?.let(::JsonPrimitive) ?: JsonNull)
        put("workspaces", buildJsonArray {
            for ((id, name) in names) add(buildJsonObject { put("workspace", id); put("name", name) })
        })
    }.toString()

    fun createTools(memory: FileSpace? = null, images: ImageSnapshot? = null, shared: FileSpace? = null): List<AgentTool> {
        // The Android application UID can see every assistant. A working directory is not a sandbox.
        val local = phone.toolsForRun(home, memory, images, shared).associateBy { it.definition.name }
        // Each target has exactly one set of read observations for this registry, including read_image.
        val opened = ConcurrentHashMap<String, Map<String, AgentTool>>().apply { put(LOCAL_WORKSPACE_ID, local) }
        val opening = targets.mapValues { Mutex() }
        suspend fun resolve(id: String): Map<String, AgentTool>? {
            opened[id]?.let { return it }
            val target = targets[id] ?: return null
            return opening.getValue(id).withLock {
                opened[id]?.let { return@withLock it }
                val endpoint = target.open() ?: return@withLock null
                val status = endpoint.workspace.status
                if (status.id != id || status.kind != EnvironmentKind.SSH_REMOTE) return@withLock null
                (endpoint.workspace.createTools(null, images, commands = commands) + createCommandTools(endpoint.shell, commands, id))
                    .associateBy { it.definition.name }.also { opened[id] = it }
            }
        }
        val catalog = local.values.map { it.definition } + if (targets.isEmpty()) emptyList() else commandDefinitions
        return catalog.map { source ->
            object : AgentTool {
                override val definition = source.withWorkspace(memory != null || shared != null)
                override val turnWork = commands.takeIf { source in commandDefinitions }
                override fun supportsParallelExecution(arguments: JsonObject): Boolean =
                    source.name == SHELL_OUTPUT || local[source.name]?.supportsParallelExecution(JsonObject(arguments - "workspace")) == true
                override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

                private val fileScope = "scope" in source.parametersSchema.getValue("properties").jsonObject

                override fun workspaceFor(arguments: JsonObject): ToolWorkspace? {
                    if ("scope" in arguments && (!fileScope || arguments["scope"].patchString() != WORKSPACE_SCOPE)) return null
                    val id = (if ("workspace" in arguments) arguments["workspace"].patchString() else defaultId) ?: return null
                    if (source in commandDefinitions && id !in targets) return null
                    return publicTarget(id)
                }

                override suspend fun prepare(arguments: JsonObject): PreparedTool {
                    if ("scope" in arguments) {
                        if (!fileScope) return invalid("invalid_scope")
                        when (arguments["scope"].patchString()) {
                            MEMORY_SCOPE, SHARED_SCOPE -> return if ("workspace" in arguments) invalid("memory_has_no_workspace")
                                else local.getValue(source.name).prepare(arguments)
                            WORKSPACE_SCOPE -> Unit
                            else -> return invalid("invalid_scope")
                        }
                    }
                    val route = workspaceFor(arguments) ?: return invalid(when {
                        "workspace" !in arguments -> "no_default_workspace"
                        arguments["workspace"].patchString().isNullOrBlank() -> "invalid_workspace"
                        else -> "workspace_unavailable"
                    })
                    val target = route.receiptFields()
                    return try {
                        val actual = resolve(route.id)?.get(definition.name) ?: return invalid("workspace_unavailable", target)
                        val prepared = actual.prepare(JsonObject(arguments - "workspace"))
                        prepared.failure?.let { return PreparedTool(it.atTarget(target)) }
                        val preview = buildJsonObject {
                            prepared.preview?.forEach { (key, value) -> put(key, value) }
                            put("workspace", route.id)
                            put("workspaceName", targets[route.id]?.approvalLabel ?: route.name)
                        }
                        PreparedTool(preview, prepared.requiresExplicitApproval) {
                            try {
                                prepared().atTarget(target)
                            } catch (e: Exception) {
                                failed(e, target)
                            }
                        }
                    } catch (e: Exception) {
                        PreparedTool(failed(e, target))
                    }
                }
            }
        }
    }

    private fun ToolDefinition.withWorkspace(memory: Boolean): ToolDefinition {
        val properties = parametersSchema.getValue("properties").jsonObject
        val shell = this in commandDefinitions
        val needsTarget = shell && (defaultId == null || defaultId !in targets)
        val parameter = buildJsonObject {
            if (shell) put("enum", JsonArray(targets.keys.map(::JsonPrimitive)))
            put("type", "string")
            put("description", buildString {
                append("Device ID from workspaces. ")
                append(if (defaultId == null || needsTarget) "No default is available; ask which device to use if unspecified." else "Omit for defaultWorkspace.")
                if (memory && "scope" in properties) append(" Omit for memory scopes.")
            })
        }
        val fields = JsonObject(properties + ("workspace" to parameter))
        val schema = parametersSchema + ("properties" to fields)
        return copy(parametersSchema = JsonObject(if (needsTarget) schema + ("required" to
            JsonArray(parametersSchema.getValue("required").jsonArray + JsonPrimitive("workspace"))) else schema))
    }

    private fun ToolExecutionResult.atTarget(target: JsonObject): ToolExecutionResult {
        val body = Json.parseToJsonElement(contentJson).jsonObject
        return copy(contentJson = JsonObject(body + target).toString())
    }

    private suspend fun failed(error: Exception, target: JsonObject): ToolExecutionResult {
        if (error is CancellationException) throw error
        currentCoroutineContext().ensureActive()
        if (error is SshHostChanged) return failure("ssh_host_changed", target)
        return failure("workspace_operation_failed", target, error.message)
    }

    private fun invalid(code: String, target: JsonObject? = null) = PreparedTool(failure(code, target))

    private fun failure(code: String, target: JsonObject?, detail: String? = null) = ToolExecutionResult(
        ToolOutcomeStatus.FAILED, buildJsonObject {
            target?.forEach { (key, value) -> put(key, value) }
            put("ok", false)
            put("error", code)
            if (detail != null) put("message", detail)
        }.toString(),
    )
}
