package com.henry.dalapp.storage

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
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * 极简透明的长期记忆仓：
 * - 磁盘真相：应用私有目录下可读可改的纯文本 Markdown (.md) 文件；
 * - 检索索引：同步写入 Room SQLite FTS4 表 + LIKE 兜底，中英文检索都能稳命中。
 */
class MarkdownMemoryRepository(
    private val memoryRoot: File,
    private val memoryDao: MemoryDao,
) {
    init {
        if (!memoryRoot.exists()) memoryRoot.mkdirs()
    }

    private fun resolveSafeMarkdown(rawPath: String): Pair<String, File> {
        val cleaned = rawPath.trim()
            .removePrefix("/")
            .removePrefix("\\")
            .let { if (it.endsWith(".md", ignoreCase = true)) it else "$it.md" }
        val canonicalRoot = memoryRoot.canonicalFile
        val target = File(canonicalRoot, cleaned).canonicalFile
        val within = target.path == canonicalRoot.path || target.path.startsWith(canonicalRoot.path + File.separator)
        if (!within) throw SecurityException("Memory path escapes memory root: $rawPath")
        val normalizedRel = canonicalRoot.toPath().relativize(target.toPath()).toString().replace('\\', '/')
        return normalizedRel to target
    }

    suspend fun writeMemory(rawPath: String, content: String): MemoryDocEntity = withContext(Dispatchers.IO) {
        val (rel, file) = resolveSafeMarkdown(rawPath)
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
        val entity = indexEntityFor(rel, file, content)
        memoryDao.upsert(entity)
        entity
    }

    /** 备份恢复用：只解析目标文件与索引行，由调用方统一落盘与入库。 */
    internal suspend fun prepareRestore(rawPath: String, content: String): Pair<File, MemoryDocEntity> {
        val (rel, file) = resolveSafeMarkdown(rawPath)
        return file to indexEntityFor(rel, file, content)
    }

    private suspend fun indexEntityFor(rel: String, file: File, content: String): MemoryDocEntity {
        val title = content.lineSequence()
            .firstOrNull { it.trim().startsWith("#") }
            ?.trim()
            ?.trimStart('#')
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: file.nameWithoutExtension
        val existing = memoryDao.findByPath(rel)
        return MemoryDocEntity(
            rowid = existing?.rowid ?: 0L,
            path = rel,
            title = title,
            body = content,
            updatedAt = System.currentTimeMillis(),
        )
    }

    suspend fun readMemory(rawPath: String): String? = withContext(Dispatchers.IO) {
        val (_, file) = resolveSafeMarkdown(rawPath)
        if (file.exists() && file.isFile) file.readText(Charsets.UTF_8) else null
    }

    suspend fun deleteMemory(rawPath: String) = withContext(Dispatchers.IO) {
        val (rel, file) = resolveSafeMarkdown(rawPath)
        if (file.exists()) file.delete()
        memoryDao.deleteByPath(rel)
    }

    suspend fun search(query: String): List<MemoryDocEntity> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val ftsHits = runCatching {
            val safe = trimmed.replace("\"", " ").trim()
            if (safe.isNotEmpty()) memoryDao.searchFts("\"$safe\"") else emptyList()
        }.getOrDefault(emptyList())
        val likeHits = memoryDao.searchLike(trimmed)
        val merged = LinkedHashMap<String, MemoryDocEntity>()
        ftsHits.forEach { merged[it.path] = it }
        likeHits.forEach { merged.putIfAbsent(it.path, it) }
        merged.values.toList()
    }

    suspend fun listPaths(): List<String> = withContext(Dispatchers.IO) {
        val rootPath = memoryRoot.canonicalFile.toPath()
        memoryRoot.walkTopDown()
            .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
            .map { rootPath.relativize(it.canonicalFile.toPath()).toString().replace('\\', '/') }
            .sorted()
            .toList()
    }

    suspend fun buildPromptSummary(maxChars: Int = 2_400): String = withContext(Dispatchers.IO) {
        val files = memoryRoot.walkTopDown()
            .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
            .sortedByDescending { it.lastModified() }
            .toList()
        if (files.isEmpty()) return@withContext ""
        val sb = StringBuilder()
        val canonicalRoot = memoryRoot.canonicalFile.toPath()
        for (f in files) {
            val rel = canonicalRoot.relativize(f.canonicalFile.toPath()).toString().replace('\\', '/')
            val snippet = f.readText(Charsets.UTF_8).trim().take(600)
            val entry = "### $rel\n$snippet\n\n"
            if (sb.length + entry.length > maxChars) break
            sb.append(entry)
        }
        sb.toString().trim()
    }

    fun createTools(): List<AgentTool> = listOf(
        object : AgentTool {
            override val definition = ToolDefinition(
                name = "memory_list",
                description = "List all saved long-term Markdown memory files.",
                parametersSchema = buildJsonObject { put("type", JsonPrimitive("object")) },
                readOnly = true,
            )

            override suspend fun execute(arguments: JsonObject): ToolExecutionResult = withContext(Dispatchers.IO) {
                val rootPath = memoryRoot.canonicalFile.toPath()
                val items = memoryRoot.walkTopDown()
                    .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
                    .map { rootPath.relativize(it.canonicalFile.toPath()).toString().replace('\\', '/') }
                    .sorted()
                    .toList()
                ToolExecutionResult(
                    status = ToolOutcomeStatus.SUCCEEDED,
                    contentJson = buildJsonObject {
                        put("ok", JsonPrimitive(true))
                        put("files", buildJsonArray { items.forEach { add(JsonPrimitive(it)) } })
                    }.toString(),
                    summary = "列出记忆 (${items.size} 条)",
                )
            }
        },
        object : AgentTool {
            override val definition = ToolDefinition(
                name = "memory_read",
                description = "Read a Markdown long-term memory file by relative path.",
                parametersSchema = buildJsonObject {
                    put("type", JsonPrimitive("object"))
                    put("properties", buildJsonObject { put("path", buildJsonObject { put("type", JsonPrimitive("string")) }) })
                    put("required", buildJsonArray { add(JsonPrimitive("path")) })
                },
                readOnly = true,
            )

            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                val path = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val text = readMemory(path) ?: return ToolExecutionResult(
                    status = ToolOutcomeStatus.FAILED,
                    contentJson = buildJsonObject {
                        put("ok", JsonPrimitive(false))
                        put("error", JsonPrimitive("Memory not found: $path"))
                    }.toString(),
                )
                return ToolExecutionResult(
                    status = ToolOutcomeStatus.SUCCEEDED,
                    contentJson = buildJsonObject {
                        put("ok", JsonPrimitive(true))
                        put("path", JsonPrimitive(path))
                        put("content", JsonPrimitive(text))
                    }.toString(),
                    summary = "读取记忆 $path",
                )
            }
        },
        object : AgentTool {
            override val definition = ToolDefinition(
                name = "memory_write",
                description = "Create or update a Markdown long-term memory file and update its full-text index.",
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

            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                val path = arguments["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val content = arguments["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val doc = writeMemory(path, content)
                return ToolExecutionResult(
                    status = ToolOutcomeStatus.SUCCEEDED,
                    contentJson = buildJsonObject {
                        put("ok", JsonPrimitive(true))
                        put("path", JsonPrimitive(doc.path))
                        put("title", JsonPrimitive(doc.title))
                    }.toString(),
                    summary = "保存记忆 ${doc.path}",
                )
            }
        },
        object : AgentTool {
            override val definition = ToolDefinition(
                name = "memory_search",
                description = "Full-text search across long-term Markdown memories.",
                parametersSchema = buildJsonObject {
                    put("type", JsonPrimitive("object"))
                    put("properties", buildJsonObject { put("query", buildJsonObject { put("type", JsonPrimitive("string")) }) })
                    put("required", buildJsonArray { add(JsonPrimitive("query")) })
                },
                readOnly = true,
            )

            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                val q = arguments["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val hits = search(q)
                return ToolExecutionResult(
                    status = ToolOutcomeStatus.SUCCEEDED,
                    contentJson = buildJsonObject {
                        put("ok", JsonPrimitive(true))
                        put(
                            "results",
                            buildJsonArray {
                                for (doc in hits) {
                                    add(
                                        buildJsonObject {
                                            put("path", JsonPrimitive(doc.path))
                                            put("title", JsonPrimitive(doc.title))
                                            put("excerpt", JsonPrimitive(doc.body.take(400)))
                                        },
                                    )
                                }
                            },
                        )
                    }.toString(),
                    summary = "检索记忆 \"$q\" (${hits.size} 条命中)",
                )
            }
        },
    )
}
