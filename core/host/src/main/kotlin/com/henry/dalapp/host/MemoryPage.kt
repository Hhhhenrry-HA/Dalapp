package com.henry.dalapp.host

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Frame a snapshot independently of SSH framing. Offsets count UTF-16 units, never split a pair. */
@Serializable
data class MemoryPage(val offset: Int = 0, val data: String = "", val more: Boolean = false, val digest: String = "") {
    override fun toString() = "MemoryPage(offset=$offset, more=$more)"
    companion object {
        // Even with six-byte JSON escaping this fits the request budget.
        const val PAGE = 256 * 1024
        const val MAX = 16 * 1024 * 1024
        fun slice(text: String, offset: Int, digest: String): MemoryPage {
            require(offset in text.indices)
            var end = minOf(text.length, offset + PAGE)
            if (text[end - 1].isHighSurrogate()) end--
            return MemoryPage(offset, text.substring(offset, end), end < text.length, digest)
        }
    }
}

@Serializable
data class MemoryDelta(val base: Map<String, String>, val incoming: Map<String, String>) {
    override fun toString() = "MemoryDelta(${base.size}, ${incoming.size})"
}

fun encodeSharedMemory(docs: Map<String, String>): String = HostWire.json.encodeToString(docs.toSortedMap().toMap()).also {
    require(it.length <= MemoryPage.MAX && it.encodeToByteArray().size <= MemoryPage.MAX) { "Shared memory exceeds the synchronization limit" }
}

class MemoryTransfer(private val digest: String, private val limit: Int) {
    private val text = StringBuilder()
    val offset get() = text.length
    fun accept(page: MemoryPage): String? {
        require(page.offset == offset && page.digest == digest && page.data.length in 1..MemoryPage.PAGE)
        require(page.data.length <= limit - offset)
        text.append(page.data)
        if (page.more) return null
        return text.toString().also { require(contentDigest(it) == digest) }
    }
}
