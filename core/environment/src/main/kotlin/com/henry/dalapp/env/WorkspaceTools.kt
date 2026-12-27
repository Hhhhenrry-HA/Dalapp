package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.READ_IMAGE_TOOL_NAME
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import java.io.File

object ToolNames {
    const val LS = "ls"
    const val GLOB = "glob"
    const val GREP = "grep"
    const val READ = "read"
    const val READ_IMAGE = READ_IMAGE_TOOL_NAME
    const val WRITE = "write"
    const val APPLY_PATCH = "apply_patch"
    const val MOVE = "move"
    const val DELETE = "delete"
    const val SHELL = "shell"
    const val PRESENT = com.henry.dalapp.agent.PRESENT_TOOL_NAME
    const val READ_OFFICE = com.henry.dalapp.agent.READ_OFFICE_TOOL_NAME
    const val EDIT_OFFICE = "edit_office"
}

enum class EnvironmentKind(val labelZh: String) {
    LOCAL_WORKSPACE("本机工作区"),
    SERVER_WORKSPACE("服务器工作区"),
    SSH_REMOTE("远程 SSH"),
    /** A real folder registered on a Dalapp host. Never the assistant's own workspace. */
    PROJECT_WORKSPACE("项目工作区"),
}

data class EnvironmentStatus(
    val id: String,
    val name: String,
    val kind: EnvironmentKind,
    val rootPath: String,
    val ready: Boolean,
    val detail: String = "",
)

fun interface ImageSnapshot {
    val supportsWebP: Boolean get() = true
    fun save(name: String, mime: String, bytes: ByteArray): MessageAttachment
}

internal val ImageSnapshot.formatList: String
    get() = if (supportsWebP) "PNG, JPEG, WebP or GIF" else "PNG, JPEG or GIF"

interface WorkspacePort {
    val status: EnvironmentStatus
    val files: FileSpace

    fun createTools(memory: FileSpace? = null, images: ImageSnapshot? = null, shared: FileSpace? = null,
                    commands: CommandSession? = null): List<AgentTool> =
        toolsForRun(RunFiles(files), memory, images, shared, commands)
}

internal fun WorkspacePort.toolsForRun(workspace: RunFiles, memory: FileSpace?, images: ImageSnapshot?,
                                       shared: FileSpace?, commands: CommandSession? = null): List<AgentTool> {
    check(workspace.space === files)
    val documents = memory?.let(::RunFiles)
    val common = shared?.let(::RunFiles)
    return fileDefinitions(memory != null, images, shared != null).map {
        FileTool(it, workspace, documents, common, images, status, commands)
    }
}

class LocalDirectoryWorkspace(
    rootDir: File,
    override val status: EnvironmentStatus = EnvironmentStatus(
        id = LOCAL_WORKSPACE_ID,
        name = "本机工作区",
        kind = EnvironmentKind.LOCAL_WORKSPACE,
        rootPath = rootDir.absolutePath,
        ready = true,
        detail = rootDir.name,
    ),
    links: WorkspaceFileLinks = WorkspaceFileLinks.Unix,
) : WorkspacePort {
    override val files = FileSpace(LocalFiles(rootDir.toPath(), status.kind, links))
}

private class FileTool(
    override val definition: ToolDefinition,
    private val workspace: RunFiles,
    private val memory: RunFiles?,
    private val shared: RunFiles?,
    private val images: ImageSnapshot?,
    private val status: EnvironmentStatus,
    private val commands: CommandSession?,
) : AgentTool {
    private val outputField = status.kind.outputField
    private val name get() = definition.name
    private val fields = definition.parametersSchema.getValue("properties").jsonObject.keys

    override fun supportsParallelExecution(arguments: JsonObject): Boolean = when (name) {
        ToolNames.LS, ToolNames.GLOB, ToolNames.GREP, ToolNames.READ -> true
        else -> false
    }

    override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool {
        val scope = if ("scope" in arguments) arguments["scope"].patchString() else WORKSPACE_SCOPE
        return try {
            require(arguments.keys.all { it in fields }) { "Unexpected argument for $name: ${arguments.keys - fields}" }
            val files = when (scope) {
                WORKSPACE_SCOPE -> workspace
                MEMORY_SCOPE -> requireNotNull(memory) { "Memory is not available." }
                SHARED_SCOPE -> requireNotNull(shared) { "Shared memory is not available." }
                else -> error("Unknown file scope.")
            }
            if (scope == WORKSPACE_SCOPE) commands?.conflict(status.id)?.let { return it }
            val mutation = if (definition.readOnly) null else files.space.exclusive { files.plan(name, arguments) }
            val action: suspend () -> ToolExecutionResult = {
                try {
                    if (mutation == null && name != ToolNames.READ_IMAGE) {
                        files.space.readShared {
                            currentCoroutineContext().ensureActive()
                            // A project folder is a real repository: skip what git itself ignores.
                            val gitIgnore = scope == WORKSPACE_SCOPE && status.kind == EnvironmentKind.PROJECT_WORKSPACE
                            result(scope, files.query(name, arguments, gitIgnore))
                        }
                    } else files.space.exclusive {
                        currentCoroutineContext().ensureActive()
                        if (mutation == null) readImage(arguments) else {
                            val warning = mutation.batch.commit()
                            result(scope, buildJsonObject {
                                for ((key, value) in mutation.receipt) put(key, value)
                                if (warning != null) put("warning", warning)
                                if (outputField != null && scope == WORKSPACE_SCOPE && mutation.outputs.isNotEmpty()) {
                                    put(outputField, JsonArray(mutation.outputs.map(::JsonPrimitive)))
                                }
                            })
                        }
                    }
                } catch (error: Exception) {
                    failure(scope, error)
                }
            }
            PreparedTool(mutation?.receipt, action)
        } catch (error: Exception) {
            PreparedTool(failure(scope, error))
        }
    }

    private suspend fun readImage(args: JsonObject): ToolExecutionResult {
        val fs = workspace.space.view
        val path = fs.path(requireNotNull(args["path"].patchString()) { "Expected an image path." })
        val sink = checkNotNull(images)
        val mime = requireNotNull(imageType(path)?.takeIf { sink.supportsWebP || it != "image/webp" }) {
            "Expected a ${sink.formatList} file."
        }
        val entry = fs.stat(path) ?: throw FilePathFailure("file_not_found", path, "File not found: $path")
        (workspace.space.backend as? LocalFiles)?.checkProductSource(path)
        val bytes = fs.read(path, entry.size)
        currentCoroutineContext().ensureActive()
        if (fs.stat(path) != entry) throw WorkspaceConflict(listOf(path))
        val snapshot = sink.save(path.substringAfterLast('/'), mime, bytes)
        currentCoroutineContext().ensureActive()
        workspace.observeBinary(path, entry, bytes)
        return result(WORKSPACE_SCOPE, buildJsonObject {
            put("path", path)
            put("mimeType", mime)
            put("sizeBytes", bytes.size)
            put("imageMimeType", snapshot.mimeType)
            put("imageBytes", snapshot.sizeBytes)
        }, listOf(snapshot))
    }

    private suspend fun failure(scope: String?, error: Exception): ToolExecutionResult {
        if (error is CancellationException) throw error
        currentCoroutineContext().ensureActive()
        val code = when (error) {
            is FilePathFailure -> error.code
            is PatchFailure -> error.issue["code"].patchString() ?: "patch_failed"
            is WorkspaceConflict -> "workspace_conflict"
            is IncompleteCommit -> "rollback_unconfirmed"
            is SshHostChanged -> "ssh_host_changed"
            is SecurityException -> "invalid_path"
            else -> "file_operation_failed"
        }
        val detail = error.fileErrorDetail()
        return result(scope, buildJsonObject {
            put("ok", false)
            put("error", code)
            put("message", detail)
            if (error is FilePathFailure) put("path", error.path)
            if (error is WorkspaceConflict) put("conflictPaths", JsonArray(error.paths.map(::JsonPrimitive)))
            if (error is IncompleteCommit) put("recoveryPath", error.recoveryPath)
            if (name == ToolNames.APPLY_PATCH) {
                put("phase", "failed")
                val issue = (error as? PatchFailure)?.issue ?: (error as? WorkspaceConflict)?.detail
                put("issue", issue ?: patchIssue(code, detail))
            }
        })
    }

    private fun result(scope: String?, data: JsonObject, attachments: List<MessageAttachment> = emptyList()): ToolExecutionResult {
        val ok = data["ok"] != JsonPrimitive(false)
        val payload = buildJsonObject {
            put("ok", ok)
            if (scope != null) put("scope", scope)
            for ((key, value) in data) put(key, value)
        }
        return ToolExecutionResult(if (ok) ToolOutcomeStatus.SUCCEEDED else ToolOutcomeStatus.FAILED,
            payload.toString(), attachments = attachments)
    }
}
