package com.henry.dalapp.storage

import com.henry.dalapp.env.FileSpace
import com.henry.dalapp.env.isFileStagingPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

/** Markdown is authoritative. The local editor, backup and tool runs share this space, including during SSH runs. */
class MarkdownMemoryRepository(
    private val memoryRoot: File,
    private val memoryDao: MemoryDao,
) {
    val files = FileSpace.markdown(memoryRoot) { updates ->
        val rows = updates.mapNotNull { (path, text) -> text?.let { indexEntityFor(path, memoryRoot.resolve(path), it) } }
        // Remove old FTS content before replacing rows; the entire set changes in one Room transaction.
        memoryDao.applyDocumentChanges(updates.keys.toList(), rows)
    }

    private fun resolveSafeMarkdown(rawPath: String): Pair<String, File> {
        val name = rawPath.removePrefix("/").removePrefix("\\")
        require(name.isNotBlank() && !isFileStagingPath(name))
        val rel = if (name.endsWith(".md", ignoreCase = true)) name else "$name.md"
        val root = memoryRoot.canonicalFile
        var target = root
        for (part in rel.split('/')) {
            require(part.isNotBlank() && part != "." && part != ".." && '\\' !in part)
            target = target.resolve(part)
            require(!Files.isSymbolicLink(target.toPath())) { "Cannot follow a memory link" }
        }
        require(target.canonicalFile == target && target.path.startsWith(root.path + File.separator))
        return rel to target
    }

    suspend fun saveIfCurrent(rawPath: String, content: String, original: String?): Boolean {
        val (path, _) = withContext(Dispatchers.IO) { resolveSafeMarkdown(rawPath) }
        return files.editDocument(path, content) { it == original }
    }

    suspend fun deleteIfCurrent(expected: MemoryDocEntity): Boolean =
        files.editDocument(expected.path, null) { it == expected.body && memoryDao.findByPath(expected.path) == expected }

    /** Backup restore holds files.exclusive across filesystem replacement and the restore transaction. */
    internal suspend fun prepareRestore(rawPath: String, content: String): Pair<File, MemoryDocEntity> {
        val (rel, file) = resolveSafeMarkdown(rawPath)
        return file to indexEntityFor(rel, file, content)
    }

    private suspend fun indexEntityFor(rel: String, file: File, content: String): MemoryDocEntity {
        val title = content.lineSequence().firstOrNull { it.trim().startsWith("#") }
            ?.trim()?.trimStart('#')?.trim()?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
        return MemoryDocEntity(
            rowid = memoryDao.findRowIdByPath(rel) ?: 0L,
            path = rel,
            title = title,
            body = content,
            updatedAt = System.currentTimeMillis(),
        )
    }

    suspend fun readMemory(rawPath: String): String? {
        val (path, _) = withContext(Dispatchers.IO) { resolveSafeMarkdown(rawPath) }
        return files.readDocument(path)
    }

    suspend fun search(query: String): List<MemoryDocEntity> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val safe = trimmed.replace("\"", " ").trim()
        memoryDao.search(safe.takeIf { it.isNotEmpty() }?.let { "\"$it\"" }, trimmed)
    }

    private fun documents(): Sequence<File> = memoryRoot.walkTopDown()
        .onEnter { !isFileStagingPath(it.name) && !Files.isSymbolicLink(it.toPath()) }
        .onFail { _, error -> throw error }
        .filter { it.isFile && it.extension.equals("md", true) && !isFileStagingPath(it.name) && !Files.isSymbolicLink(it.toPath()) }

    internal suspend fun snapshot(): Map<String, String> = files.exclusive {
        documents().associate { it.relativeTo(memoryRoot).invariantSeparatorsPath to it.readText() }
    }

    suspend fun buildPromptSummary(maxChars: Int = 2_400): String = files.exclusive {
        val sb = StringBuilder()
        for (file in documents().sortedByDescending { it.lastModified() }) {
            val path = file.relativeTo(memoryRoot).invariantSeparatorsPath
            val snippet = file.bufferedReader().use { reader ->
                val buffer = CharArray(600)
                val count = reader.read(buffer).coerceAtLeast(0)
                String(buffer, 0, if (count > 0 && buffer[count - 1].isHighSurrogate()) count - 1 else count).trim()
            }
            val entry = "### $path\n$snippet\n\n"
            if (sb.length + entry.length > maxChars) break
            sb.append(entry)
        }
        sb.toString().trim()
    }
}
