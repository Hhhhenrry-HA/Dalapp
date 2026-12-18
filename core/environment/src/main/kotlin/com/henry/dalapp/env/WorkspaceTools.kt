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

    // Stored tool calls still need labels and output links. These are never registered for execution.
    const val EDIT = "edit"
    const val LIST_DIR = "list_dir"
    const val MEMORY_LIST = "memory_list"
    const val MEMORY_READ = "memory_read"
    const val MEMORY_WRITE = "memory_write"
    const val MEMORY_SEARCH = "memory_search"
}

enum class EnvironmentKind(val labelZh: String) {
    LOCAL_WORKSPACE("本机工作区"),
    LOCAL_LINUX("本机 Ubuntu"),
    SSH_REMOTE("远程 SSH"),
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
    fun save(name: String, mime: String, bytes: ByteArray): MessageAttachment
}

interface WorkspacePort {
    val status: EnvironmentStatus
    val files: FileSpace

    fun createTools(memory: FileSpace? = null, images: ImageSnapshot? = null): List<AgentTool> {
        val workspace = RunFiles(files)
        val documents = memory?.let(::RunFiles)
        return fileDefinitions(memory != null, images != null).map {
            FileTool(it, workspace, documents, images, status.kind == EnvironmentKind.LOCAL_WORKSPACE)
        }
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
) : WorkspacePort {
    override val files = FileSpace(LocalFiles(rootDir))
}

private class FileTool(
    override val definition: ToolDefinition,
    private val workspace: RunFiles,
    private val memory: RunFiles?,
    private val images: ImageSnapshot?,
    private val local: Boolean,
) : AgentTool {
    private val name get() = definition.name
    private val fields = definition.parametersSchema.getValue("properties").jsonObject.keys

    override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool {
        val scope = if ("scope" in arguments) arguments["scope"].patchString() else WORKSPACE_SCOPE
        return try {
            require(arguments.keys.all { it in fields }) { "Unexpected argument for $name: ${arguments.keys - fields}" }
            val files = when (scope) {
                WORKSPACE_SCOPE -> workspace
                MEMORY_SCOPE -> requireNotNull(memory) { "Memory is not available." }
                else -> error("Unknown file scope.")
            }
            val mutation = if (definition.readOnly) null else files.space.exclusive { files.plan(name, arguments) }
            val action: suspend () -> ToolExecutionResult = {
                try {
                    files.space.exclusive {
                        currentCoroutineContext().ensureActive()
                        when {
                            mutation != null -> {
                                val warning = mutation.batch.commit()
                                result(scope, buildJsonObject {
                                    for ((key, value) in mutation.receipt) put(key, value)
                                    if (warning != null) put("warning", warning)
                                    if (local && scope == WORKSPACE_SCOPE && mutation.outputs.isNotEmpty()) {
                                        put(LOCAL_WORKSPACE_OUTPUTS, JsonArray(mutation.outputs.map(::JsonPrimitive)))
                                    }
                                })
                            }
                            name == ToolNames.READ_IMAGE -> readImage(arguments)
                            else -> result(scope, files.query(name, arguments))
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
        val mime = requireNotNull(imageType(path)) { "Expected a PNG, JPEG, WebP or GIF file." }
        val entry = fs.stat(path) ?: throw FilePathFailure("file_not_found", path, "File not found: $path")
        val bytes = fs.read(path)
        currentCoroutineContext().ensureActive()
        val snapshot = checkNotNull(images).save(path.substringAfterLast('/'), mime, bytes)
        workspace.observeImage(path, entry, bytes)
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
        return result(scope, buildJsonObject {
            put("ok", false)
            put("error", code)
            put("message", error.message.orEmpty())
            if (error is FilePathFailure) put("path", error.path)
            if (error is WorkspaceConflict) put("conflictPaths", JsonArray(error.paths.map(::JsonPrimitive)))
            if (error is IncompleteCommit) put("recoveryPath", error.recoveryPath)
            if (name == ToolNames.APPLY_PATCH) {
                put("phase", "failed")
                val issue = (error as? PatchFailure)?.issue ?: (error as? WorkspaceConflict)?.detail
                put("issue", issue ?: patchIssue(code, error.message.orEmpty()))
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
