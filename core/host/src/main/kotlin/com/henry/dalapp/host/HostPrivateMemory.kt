package com.henry.dalapp.host

import com.henry.dalapp.model.WorkspacePath
import kotlinx.serialization.Serializable

const val HOST_PRIVATE_MEMORY_READ = "privateMemoryRead"
const val HOST_PRIVATE_MEMORY_WRITE = "privateMemoryWrite"
const val HOST_MEMORY_MAX_DOCUMENT_BYTES = 256 * 1024
const val HOST_MEMORY_MAX_PATH_LENGTH = 512
const val HOST_MEMORY_MAX_QUERY_LENGTH = 256

/** This request is nested under the existing authenticated assistant ID, never a memory scope. */
@Serializable
data class HostPrivateMemoryRequest(
    val operation: HostPrivateMemoryOperation,
    val query: String = "",
    val afterPath: String? = null,
    val path: String? = null,
    val original: String? = null,
    val content: String? = null,
) {
    override fun toString() = "HostPrivateMemoryRequest(operation=$operation)"
}

@Serializable
enum class HostPrivateMemoryOperation { LIST, OPEN, SAVE, DELETE, PERSONA }

@Serializable
data class HostPrivateMemoryReply(
    val entries: List<HostPrivateMemoryEntry> = emptyList(),
    val next: String? = null,
    val document: String? = null,
) {
    override fun toString() = "HostPrivateMemoryReply(entries=${entries.size}, next=${next != null})"
}

@Serializable
data class HostPrivateMemoryEntry(val path: String, val title: String, val preview: String)

/** Uses the same relative Markdown file contract as the tool/editor boundary. */
fun hostedMemoryPath(path: String): Boolean = path.length <= HOST_MEMORY_MAX_PATH_LENGTH &&
    path.endsWith(".md", ignoreCase = true) && path.none(Char::isISOControl) && WorkspacePath.segments(path) != null

fun hostedMemoryDocument(text: String): Boolean = '\u0000' !in text && WorkspacePath.isUtf8(text) &&
    text.encodeToByteArray().size <= HOST_MEMORY_MAX_DOCUMENT_BYTES
