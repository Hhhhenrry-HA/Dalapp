package com.henry.dalapp.host

import com.henry.dalapp.model.WorkspacePath
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/** The client can name a committed output, not a path on the remote machine. */
@Serializable
data class HostFileRequest(val receiptId: String, val index: Int, val offset: Long = 0, val taskRunId: String = "")

@Serializable
data class HostFileChunk(val offset: Long, val size: Long, val data: String, val digest: String? = null) {
    companion object { const val BYTES = 1024 * 1024 }
    override fun toString() = "HostFileChunk(offset=$offset, size=$size)"
}

/** Write only to an unpublished staging stream. A changed or incomplete file must never be published. */
suspend fun HostFileRequest.copyTo(output: OutputStream, fetch: suspend (HostFileRequest) -> HostFileChunk) {
    require(offset == 0L)
    val hash = MessageDigest.getInstance("SHA-256")
    var start = 0L
    var total = 0L
    var expected: String? = null
    do {
        currentCoroutineContext().ensureActive()
        val part = fetch(copy(offset = start))
        if (start == 0L) {
            total = part.size
            check(total in 0L..WorkspacePath.MAX_DELIVERY_BYTES)
            expected = checkNotNull(part.digest)
        }
        check(part.offset == start && part.size == total)
        val bytes = Base64.getDecoder().decode(part.data)
        check(bytes.size == minOf(HostFileChunk.BYTES, (total - start).toInt()))
        hash.update(bytes)
        output.write(bytes)
        start += bytes.size
    } while (start < total)
    check(Base64.getEncoder().encodeToString(hash.digest()) == expected)
}
