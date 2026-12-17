package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.FileSystems

object ToolNames {
    const val READ = "read"
    const val WRITE = "write"
    const val EDIT = "edit"
    const val LIST_DIR = "list_dir"
    const val GLOB = "glob"
    const val GREP = "grep"
    const val SHELL = "shell"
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

/**
 * 统一执行环境边界端口：
 * Milestone 1 实现应用私有安全目录工作区（LocalDirectoryWorkspace），
 * Milestone 2 同接口挂接本机 PRoot Ubuntu 与远程 SSH。
 */
interface WorkspacePort {
    val status: EnvironmentStatus
    fun createTools(): List<AgentTool>
}

class LocalDirectoryWorkspace(
    private val rootDir: File,
    override val status: EnvironmentStatus = EnvironmentStatus(
        id = "local-workspace",
        name = "本机工作区",
        kind = EnvironmentKind.LOCAL_WORKSPACE,
        rootPath = rootDir.absolutePath,
        ready = true,
        detail = rootDir.name,
    ),
) : WorkspacePort {

    init {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    private val canonicalRoot: File by lazy { rootDir.canonicalFile }

    internal fun resolveSafePath(relativePath: String): File {
        val cleaned = relativePath.trim().removePrefix("/").removePrefix("\\")
        val target = if (cleaned.isEmpty() || cleaned == ".") canonicalRoot else File(canonicalRoot, cleaned)
        val canonicalTarget = target.canonicalFile
        val rootPath = canonicalRoot.path
        val targetPath = canonicalTarget.path
        val within = targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)
        if (!within) {
            throw SecurityException("Path escapes workspace boundary: $relativePath")
        }
        return canonicalTarget
    }

    override fun createTools(): List<AgentTool> = listOf(
        readTool(),
        writeTool(),
        editTool(),
        listDirTool(),
        globTool(),
        grepTool(),
    )

    private fun readTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.READ,
            description = "Read a UTF-8 text file inside the active workspace with 1-based line numbers.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Relative path within workspace")) })
                        put("offset", buildJsonObject { put("type", JsonPrimitive("integer")); put("description", JsonPrimitive("1-based start line (default 1)")) })
                        put("limit", buildJsonObject { put("type", JsonPrimitive("integer")); put("description", JsonPrimitive("Max lines to return (default 200)")) })
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("path")) })
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult = withContext(Dispatchers.IO) {
            val rel = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val offset = (arguments["offset"]?.jsonPrimitive?.intOrNull ?: 1).coerceAtLeast(1)
            val limit = (arguments["limit"]?.jsonPrimitive?.intOrNull ?: 200).coerceIn(1, 2000)
            val file = resolveSafePath(rel)
            if (!file.exists() || !file.isFile) {
                return@withContext failResult("File not found: $rel")
            }
            val lines = file.readLines(Charsets.UTF_8)
            val startIdx = (offset - 1).coerceAtMost(lines.size)
            val endIdx = (startIdx + limit).coerceAtMost(lines.size)
            val numbered = buildString {
                for (i in startIdx until endIdx) {
                    val line = lines[i].let { if (it.length > 2000) it.take(2000) + "...[truncated]" else it }
                    append(i + 1).append(": ").append(line).append('\n')
                }
            }
            okResult(
                summary = "读取 $rel (${endIdx - startIdx}/${lines.size} 行)",
                payload = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("path", JsonPrimitive(rel))
                    put("totalLines", JsonPrimitive(lines.size))
                    put("offset", JsonPrimitive(offset))
                    put("returnedLines", JsonPrimitive(endIdx - startIdx))
                    put("content", JsonPrimitive(numbered.take(50_000)))
                },
            )
        }
    }

    private fun writeTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.WRITE,
            description = "Create or overwrite a UTF-8 text file inside the active workspace.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("content", buildJsonObject { put("type", JsonPrimitive("string")) })
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("path")); add(JsonPrimitive("content")) })
            },
            readOnly = false,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult = withContext(Dispatchers.IO) {
            val rel = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val content = arguments["content"]?.jsonPrimitive?.contentOrNull
                ?: return@withContext failResult("Missing content")
            val file = resolveSafePath(rel)
            file.parentFile?.mkdirs()
            file.writeText(content, Charsets.UTF_8)
            okResult(
                summary = "写入 $rel (${content.length} 字符)",
                payload = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("path", JsonPrimitive(rel))
                    put(LOCAL_WORKSPACE_OUTPUT, JsonPrimitive(file.relativeTo(canonicalRoot).invariantSeparatorsPath))
                    put("bytes", JsonPrimitive(content.toByteArray(Charsets.UTF_8).size))
                },
            )
        }
    }

    private fun editTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.EDIT,
            description = "Replace an exact literal string inside an existing workspace text file.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("old_string", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("new_string", buildJsonObject { put("type", JsonPrimitive("string")) })
                    },
                )
                put(
                    "required",
                    buildJsonArray {
                        add(JsonPrimitive("path"))
                        add(JsonPrimitive("old_string"))
                        add(JsonPrimitive("new_string"))
                    },
                )
            },
            readOnly = false,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult = withContext(Dispatchers.IO) {
            val rel = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val oldStr = arguments["old_string"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val newStr = arguments["new_string"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (oldStr.isEmpty()) return@withContext failResult("old_string must not be empty")
            val file = resolveSafePath(rel)
            if (!file.exists() || !file.isFile) return@withContext failResult("File not found: $rel")
            val text = file.readText(Charsets.UTF_8)
            val firstIdx = text.indexOf(oldStr)
            if (firstIdx < 0) return@withContext failResult("old_string not found in $rel")
            val secondIdx = text.indexOf(oldStr, firstIdx + oldStr.length)
            if (secondIdx >= 0) return@withContext failResult("old_string matches multiple locations in $rel; provide more context")
            val updated = text.replaceFirst(oldStr, newStr)
            file.writeText(updated, Charsets.UTF_8)
            okResult(
                summary = "修改 $rel",
                payload = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("path", JsonPrimitive(rel))
                    put(LOCAL_WORKSPACE_OUTPUT, JsonPrimitive(file.relativeTo(canonicalRoot).invariantSeparatorsPath))
                },
            )
        }
    }

    private fun listDirTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.LIST_DIR,
            description = "List immediate files and subdirectories inside the active workspace.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("path", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Relative directory path (default '.')")) })
                    },
                )
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult = withContext(Dispatchers.IO) {
            val rel = arguments["path"]?.jsonPrimitive?.contentOrNull ?: "."
            val dir = resolveSafePath(rel)
            if (!dir.exists() || !dir.isDirectory) return@withContext failResult("Directory not found: $rel")
            val entries = dir.listFiles().orEmpty().sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name })
            okResult(
                summary = "列出 $rel (${entries.size} 项)",
                payload = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("path", JsonPrimitive(rel))
                    put(
                        "entries",
                        buildJsonArray {
                            for (e in entries.take(200)) {
                                add(
                                    buildJsonObject {
                                        put("name", JsonPrimitive(e.name))
                                        put("type", JsonPrimitive(if (e.isDirectory) "dir" else "file"))
                                        if (e.isFile) put("size", JsonPrimitive(e.length()))
                                    },
                                )
                            }
                        },
                    )
                },
            )
        }
    }

    private fun globTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.GLOB,
            description = "Find workspace files matching a glob pattern (e.g. **/*.md, *.txt).",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put("properties", buildJsonObject { put("pattern", buildJsonObject { put("type", JsonPrimitive("string")) }) })
                put("required", buildJsonArray { add(JsonPrimitive("pattern")) })
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult = withContext(Dispatchers.IO) {
            val pattern = arguments["pattern"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (pattern.isBlank()) return@withContext failResult("pattern must not be blank")
            val normalizedPattern = if ('/' in pattern) pattern else "**/$pattern"
            val matcher = FileSystems.getDefault().getPathMatcher("glob:$normalizedPattern")
            val matches = canonicalRoot.walkTopDown()
                .filter { it.isFile }
                .map { canonicalRoot.toPath().relativize(it.toPath()) }
                .filter { matcher.matches(it) || matcher.matches(it.fileName) }
                .map { it.toString().replace('\\', '/') }
                .take(100)
                .toList()
            okResult(
                summary = "匹配 $pattern (${matches.size} 个文件)",
                payload = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("matches", buildJsonArray { matches.forEach { add(JsonPrimitive(it)) } })
                },
            )
        }
    }

    private fun grepTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = ToolNames.GREP,
            description = "Search text files in the workspace using a regular expression.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put("properties", buildJsonObject { put("pattern", buildJsonObject { put("type", JsonPrimitive("string")) }) })
                put("required", buildJsonArray { add(JsonPrimitive("pattern")) })
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult = withContext(Dispatchers.IO) {
            val pattern = arguments["pattern"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val regex = runCatching { Regex(pattern) }.getOrElse { return@withContext failResult("Invalid regex: ${it.message}") }
            val hits = ArrayList<JsonObject>()
            canonicalRoot.walkTopDown()
                .filter { it.isFile && it.length() <= 1_000_000 }
                .forEach { file ->
                    if (hits.size >= 100) return@forEach
                    val rel = canonicalRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                    runCatching {
                        file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                            if (hits.size < 100 && regex.containsMatchIn(line)) {
                                hits.add(
                                    buildJsonObject {
                                        put("path", JsonPrimitive(rel))
                                        put("line", JsonPrimitive(idx + 1))
                                        put("text", JsonPrimitive(line.take(300)))
                                    },
                                )
                            }
                        }
                    }
                }
            okResult(
                summary = "搜索 $pattern (${hits.size} 处命中)",
                payload = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("matches", buildJsonArray { hits.forEach(::add) })
                },
            )
        }
    }

    private fun okResult(summary: String, payload: JsonObject) = ToolExecutionResult(
        status = ToolOutcomeStatus.SUCCEEDED,
        contentJson = payload.toString(),
        summary = summary,
    )

    private fun failResult(error: String) = ToolExecutionResult(
        status = ToolOutcomeStatus.FAILED,
        contentJson = buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("error", JsonPrimitive(error))
        }.toString(),
        summary = error,
    )
}
