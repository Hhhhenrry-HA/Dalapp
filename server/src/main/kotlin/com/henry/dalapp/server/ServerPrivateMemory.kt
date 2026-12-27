package com.henry.dalapp.server

import com.henry.dalapp.agent.MemoryDescription
import com.henry.dalapp.host.*
import com.henry.dalapp.server.ServerEngine.Companion.error
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.file.Path

/** Both the model's summary and the phone editor must stay inside the same private memory tree. */
internal fun memoryPaths(root: Path, limit: Int = Int.MAX_VALUE, checkActive: () -> Unit = {},
                        include: (String) -> Boolean): List<String>? {
    val result = ArrayList<String>()
    val pending = ArrayDeque<List<String>>()
    pending.add(emptyList())
    var visited = 1 // Root was part of the original walk budget.
    while (pending.isNotEmpty()) {
        val parts = pending.removeLast()
        val complete = serverPlatform.workspace.atDirectory(root, parts) { directory ->
            for (leaf in directory) {
                checkActive()
                if (++visited > limit) return@atDirectory false
                val entry = try { directory.checked(leaf) } catch (_: java.io.IOException) { continue }
                val child = parts + leaf.toString()
                if (entry.isDirectory) pending.add(child)
                else child.joinToString("/").takeIf(include)?.let(result::add)
            }
            true
        }
        if (!complete) return null
    }
    return result
}

/** An authenticated lane supplies the only owner. This editor has no access to workspace or shared replica roots. */
internal suspend fun AssistantFiles.privateMemory(assistant: HostAssistant, req: HostRequest): HostReply {
    val input = req.privateMemory ?: return error("INVALID")
    val write = input.operation in setOf(HostPrivateMemoryOperation.SAVE, HostPrivateMemoryOperation.DELETE)
    if ((req.action == HOST_PRIVATE_MEMORY_WRITE) != write || req.memory != null) return error("INVALID")
    if (input.operation == HostPrivateMemoryOperation.PERSONA) {
        if (input != HostPrivateMemoryRequest(HostPrivateMemoryOperation.PERSONA)) return error("INVALID")
        return HostReply(true, assistants = listOf(assistant.copy(active = null)))
    }
    if (input.operation == HostPrivateMemoryOperation.LIST) {
        if (input.path != null || input.original != null || input.content != null ||
            input.query.length > HOST_MEMORY_MAX_QUERY_LENGTH || input.query.any(Char::isISOControl) ||
            input.afterPath?.let { !hostedMemoryPath(it) } == true) return error("INVALID")
    } else {
        if (input.path?.let(::hostedMemoryPath) != true || input.query.isNotEmpty() || input.afterPath != null ||
            input.original?.let { !hostedMemoryDocument(it) } == true ||
            input.content?.let { !hostedMemoryDocument(it) } == true) return error("INVALID")
        when (input.operation) {
            HostPrivateMemoryOperation.OPEN -> if (input.original != null || input.content != null) return error("INVALID")
            HostPrivateMemoryOperation.SAVE -> if (input.content == null) return error("INVALID")
            HostPrivateMemoryOperation.DELETE -> if (input.original == null || input.content != null) return error("INVALID")
            else -> return error("INVALID")
        }
    }
    return try {
        withContext(Dispatchers.IO) {
            val (root, files) = memory(assistant.id)
            when (input.operation) {
                HostPrivateMemoryOperation.LIST -> {
                    val after = input.afterPath
                    val context = currentCoroutineContext()
                    val paths = memoryPaths(root, 8192, { context.ensureActive() }) { path ->
                        hostedMemoryPath(path) && (after == null || path > after)
                    }?.sorted() ?: return@withContext error("MEMORY_LIMIT")
                    val batch = paths.take(24)
                    val query = input.query.trim()
                    val results = buildList {
                        for (path in batch) {
                            currentCoroutineContext().ensureActive()
                            // Skip unavailable bodies when browsing; opening one explains the failure.
                            val body = try { files.readDocument(path, HOST_MEMORY_MAX_DOCUMENT_BYTES.toLong()) }
                            catch (e: CancellationException) { throw e }
                            catch (_: IllegalArgumentException) { null }
                            catch (_: java.nio.file.NoSuchFileException) { continue }
                            if (query.isNotEmpty() && !path.contains(query, ignoreCase = true) && body?.contains(query, ignoreCase = true) != true) continue
                            val title = body?.lineSequence()?.firstOrNull { it.trimStart().startsWith('#') }
                                ?.trim()?.trimStart('#')?.trim()?.take(120)?.takeIf { it.isNotBlank() }
                                ?: path.substringAfterLast('/').substringBeforeLast('.')
                            val preview = body?.let { MemoryDescription.parse(it) ?: it.take(120).replace('\n', ' ') }.orEmpty()
                            add(HostPrivateMemoryEntry(path, title, preview))
                        }
                    }
                    HostReply(true, privateMemory = HostPrivateMemoryReply(results, batch.lastOrNull().takeIf { paths.size > batch.size }))
                }
                HostPrivateMemoryOperation.OPEN -> {
                    val body = files.readDocument(checkNotNull(input.path), HOST_MEMORY_MAX_DOCUMENT_BYTES.toLong())
                        ?: return@withContext error("NOT_FOUND")
                    HostReply(true, privateMemory = HostPrivateMemoryReply(document = body))
                }
                HostPrivateMemoryOperation.SAVE, HostPrivateMemoryOperation.DELETE -> {
                    if (!files.editDocument(checkNotNull(input.path), input.content, HOST_MEMORY_MAX_DOCUMENT_BYTES.toLong()) { it == input.original }) {
                        return@withContext error("STALE")
                    }
                    HostReply(true, privateMemory = HostPrivateMemoryReply())
                }
                HostPrivateMemoryOperation.PERSONA -> error("INVALID") // answered before opening storage
            }
        }
    } catch (e: CancellationException) { throw e }
    catch (_: IllegalArgumentException) { error("MEMORY_LIMIT") }
    catch (_: SecurityException) { error("MEMORY_UNAVAILABLE") }
    catch (_: java.io.IOException) { error("MEMORY_UNAVAILABLE") }
    catch (_: IllegalStateException) { error("MEMORY_UNAVAILABLE") }
}
