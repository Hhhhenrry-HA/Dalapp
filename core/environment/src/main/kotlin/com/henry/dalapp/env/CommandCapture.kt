package com.henry.dalapp.env

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.logging.Level
import java.util.logging.Logger

private val captureLog = Logger.getLogger("DalappCommandCapture")

internal const val COMMAND_STDOUT_BYTES = 40_000
internal const val COMMAND_STDERR_BYTES = 20_000
internal const val COMMAND_SPILL_BYTES = 8 * 1024 * 1024
internal const val COMMAND_PAGE_BYTES = 16_384

/** Byte counts refer to the raw stream, not to the decoded previews. */
internal data class CommandPreview(val text: String, val totalBytes: Long, val omittedBytes: Long, val storedBytes: Long)
internal data class CommandPage(val text: String, val offset: Long, val nextOffset: Long, val totalBytes: Long, val skippedBytes: Long)

class CommandCapture internal constructor(private val spillDirectory: () -> File? = { null }) : Closeable {
    internal val output = CommandStream(COMMAND_STDOUT_BYTES, spillDirectory)
    internal val error = CommandStream(COMMAND_STDERR_BYTES, spillDirectory)
    private fun sink(stream: CommandStream): OutputStream = object : OutputStream() {
        override fun write(b: Int) = stream.write(b)
        override fun write(bytes: ByteArray, off: Int, len: Int) = stream.write(bytes, off, len)
    }
    val stdout: OutputStream = sink(output)
    val stderr: OutputStream = sink(error)
    internal val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
    @Volatile internal var stopConfirmed = true
    fun started() { ready.complete(Unit) }
    fun markStopUnconfirmed() { stopConfirmed = false }

    internal fun result(exitCode: Int, timedOut: Boolean = false) = ShellExecResult(
        exitCode, output.preview().text, error.preview().text, timedOut,
    )

    override fun close() {
        try { output.close() } finally { error.close() }
    }
}

internal class CommandStream(
    limit: Int,
    private val directory: () -> File?,
    private val fileLimit: Int = COMMAND_SPILL_BYTES,
) : OutputStream() {
    private val head = ByteArray(limit / 4)
    private val tail = ByteArray(limit - head.size)
    private var total = 0L
    private var tailEnd = 0
    private var path: File? = null
    private var file: RandomAccessFile? = null
    private var stored = 0L
    private var triedSpill = false
    private var closed = false

    @Synchronized override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    @Synchronized override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (closed || length == 0) return
        val limit = head.size + tail.size
        if (total + length > limit && !triedSpill) {
            triedSpill = true
            try {
                directory()?.let { dir ->
                    path = File.createTempFile("stream-", ".bin", dir)
                    file = RandomAccessFile(checkNotNull(path), "rw")
                    val headCount = minOf(total, head.size.toLong()).toInt()
                    spill(head, 0, headCount)
                    val previousTail = tailBytes()
                    spill(previousTail, 0, previousTail.size)
                }
            } catch (failure: IOException) {
                disableSpill(failure)
            }
        }
        try {
            spill(bytes, offset, length)
        } catch (failure: IOException) {
            disableSpill(failure)
        }
        val intoHead = minOf(length.toLong(), (head.size - total).coerceAtLeast(0)).toInt()
        if (intoHead > 0) bytes.copyInto(head, total.toInt(), offset, offset + intoHead)
        val intoTail = length - intoHead
        if (intoTail >= tail.size) {
            bytes.copyInto(tail, 0, offset + length - tail.size, offset + length)
            tailEnd = 0
        } else if (intoTail > 0) {
            val chunk = minOf(intoTail, tail.size - tailEnd)
            bytes.copyInto(tail, tailEnd, offset + intoHead, offset + intoHead + chunk)
            if (chunk < intoTail) bytes.copyInto(tail, 0, offset + intoHead + chunk, offset + length)
            tailEnd = (tailEnd + intoTail) % tail.size
        }
        total += length
    }

    private fun disableSpill(failure: IOException, readable: Long = stored) {
        val writer = file
        file = null
        stored = readable
        try { writer?.close() } catch (close: IOException) { failure.addSuppressed(close) }
        captureLog.log(Level.WARNING, "Command output spill unavailable; retaining recoverable bytes", failure)
    }

    private fun spill(bytes: ByteArray, offset: Int, length: Int) {
        val writer = file ?: return
        val count = minOf(length.toLong(), fileLimit - stored).toInt()
        if (count > 0) {
            writer.write(bytes, offset, count)
            stored += count
        }
    }

    private fun tailBytes(): ByteArray {
        val size = (total - head.size).coerceIn(0L, tail.size.toLong()).toInt()
        if (size < tail.size) return tail.copyOf(size)
        if (tailEnd == 0) return tail.copyOf()
        return tail.copyOfRange(tailEnd, tail.size) + tail.copyOf(tailEnd)
    }

    @Synchronized fun preview(finished: Boolean = true): CommandPreview {
        val headCount = minOf(total, head.size.toLong()).toInt()
        val ending = tailBytes()
        if (total == headCount + ending.size.toLong()) {
            val full = head.copyOf(headCount) + ending
            val end = if (finished) full.size else utf8End(full, full.size)
            return CommandPreview(full.decodeToString(endIndex = end), total, total - end, stored)
        }
        val headEnd = utf8End(head, headCount)
        val tailStart = utf8Start(ending)
        val tailEnd = if (finished) ending.size else maxOf(tailStart, utf8End(ending, ending.size))
        val omitted = total - headEnd - (tailEnd - tailStart)
        val text = head.decodeToString(endIndex = headEnd) + "\n[omitted $omitted bytes]\n" +
            ending.decodeToString(startIndex = tailStart, endIndex = tailEnd)
        return CommandPreview(text, total, omitted, stored)
    }

    /** The latest [limit] bytes held in memory; never reads the spill file. A running stream
     * withholds an incomplete trailing character. */
    @Synchronized fun recent(limit: Int, finished: Boolean): String {
        val headCount = minOf(total, head.size.toLong()).toInt()
        val ending = tailBytes()
        val contiguous = total == headCount + ending.size.toLong()
        val retained = if (contiguous) head.copyOf(headCount) + ending else ending
        val window = retained.copyOfRange(maxOf(0, retained.size - limit), retained.size)
        val start = if (contiguous && window.size == retained.size) 0 else utf8Start(window)
        val end = if (finished) window.size else maxOf(start, utf8End(window, window.size))
        return window.decodeToString(start, end)
    }

    @Synchronized fun totalBytes(): Long = total

    @Synchronized fun page(offset: Long, limit: Int, finished: Boolean): CommandPage {
        if (offset >= total) return CommandPage("", offset, offset, total, 0)
        val headEnd = minOf(total, head.size.toLong())
        val tailStart = maxOf(headEnd, total - tail.size)
        // Pages already covered by the retained head/tail do not need the filesystem at all.
        val needsDisk = stored > headEnd && headEnd < tailStart && offset < tailStart &&
            offset + limit > headEnd
        if (needsDisk) {
            try {
                RandomAccessFile(checkNotNull(path), "r").use { reader ->
                    val length = reader.length()
                    if (length < stored) disableSpill(IOException("Command output spill was truncated"), length)
                    return readPage(offset, limit, finished, headEnd, tailStart, reader)
                }
            } catch (failure: IOException) {
                disableSpill(failure, readable = 0L)
            }
        }
        return readPage(offset, limit, finished, headEnd, tailStart, null)
    }

    private fun readPage(offset: Long, limit: Int, finished: Boolean, headEnd: Long, tailStart: Long,
                         reader: RandomAccessFile?): CommandPage {
        val diskEnd = if (reader == null) 0L else stored
        val prefixEnd = maxOf(headEnd, diskEnd)
        val from = if (offset in prefixEnd until tailStart) tailStart else offset
        // The disk prefix and retained tail may overlap. Read across their seam in the same page.
        val availableEnd = if (tailStart <= prefixEnd || from >= tailStart) total else prefixEnd
        val bytes = ByteArray(minOf(limit.toLong(), availableEnd - from).toInt())
        var written = 0
        var cursor = from
        if (cursor < headEnd) {
            val count = minOf(bytes.size.toLong(), headEnd - cursor).toInt()
            head.copyInto(bytes, 0, cursor.toInt(), cursor.toInt() + count)
            cursor += count
            written += count
        }
        val middleEnd = minOf(diskEnd, tailStart)
        if (reader != null && written < bytes.size && cursor < middleEnd) {
            val count = minOf((bytes.size - written).toLong(), middleEnd - cursor).toInt()
            reader.seek(cursor)
            reader.readFully(bytes, written, count)
            cursor += count
            written += count
        }
        if (written < bytes.size) {
            val index = (cursor - tailStart).toInt()
            tailBytes().copyInto(bytes, written, index, index + bytes.size - written)
        }
        val start = if (from != 0L) utf8Start(bytes) else 0
        val endsAtGap = from + bytes.size == availableEnd && availableEnd < total && stored <= availableEnd
        val cut = maxOf(start, utf8End(bytes, bytes.size))
        val end = if (from + bytes.size == total && finished) bytes.size else cut
        val next = from + if (endsAtGap) bytes.size else end
        return CommandPage(bytes.decodeToString(startIndex = start, endIndex = end), from, next, total,
            from - offset + start + if (endsAtGap) bytes.size - end else 0)
    }

    // Only a finished, quiescent stream can cross a worker boundary. Keep the original
    // byte positions (including any gap); decoded preview text is not a replay source.
    @Synchronized internal fun save(out: DataOutputStream) {
        check(!closed)
        out.writeLong(total)
        out.write(head, 0, minOf(total, head.size.toLong()).toInt())
        out.write(tailBytes())
        out.writeLong(stored)
        if (stored > 0) DataInputStream(checkNotNull(path).inputStream().buffered()).use { input ->
            input.copyExactly(stored) { bytes, count -> out.write(bytes, 0, count) }
        }
    }

    internal fun restore(input: DataInputStream) {
        check(total == 0L && !closed)
        total = input.readLong().also { require(it >= 0) }
        input.readFully(head, 0, minOf(total, head.size.toLong()).toInt())
        input.readFully(tail, 0, (total - head.size).coerceIn(0L, tail.size.toLong()).toInt())
        val prefix = input.readLong()
        require(prefix in 0L..minOf(total, fileLimit.toLong()))
        if (prefix == 0L) return
        val destination = File.createTempFile("stream-", ".bin", checkNotNull(directory()))
        path = destination
        destination.outputStream().buffered().use { output ->
            input.copyExactly(prefix) { bytes, count -> output.write(bytes, 0, count) }
        }
        stored = prefix
    }

    private inline fun DataInputStream.copyExactly(size: Long, consume: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(COMMAND_PAGE_BYTES)
        var remaining = size
        while (remaining > 0) {
            val count = minOf(remaining, buffer.size.toLong()).toInt()
            readFully(buffer, 0, count)
            consume(buffer, count)
            remaining -= count
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        try {
            file?.close()
        } catch (failure: IOException) {
            captureLog.log(Level.WARNING, "Cannot close command output spill", failure)
        } finally {
            file = null
            stored = 0
            val spillPath = path
            path = null
            try { spillPath?.let { Files.deleteIfExists(it.toPath()) } } catch (failure: IOException) {
                captureLog.log(Level.WARNING, "Cannot delete command output spill", failure)
            }
        }
    }
}

private fun utf8Start(bytes: ByteArray): Int = bytes.indexOfFirst { it.toInt() and 0xc0 != 0x80 }.let {
    if (it < 0) bytes.size else it
}

private fun utf8End(bytes: ByteArray, end: Int): Int {
    var start = end - 1
    while (start >= 0 && end - start <= 4 && bytes[start].toInt() and 0xc0 == 0x80) start--
    if (start < 0 || end - start > 4) return end
    val lead = bytes[start].toInt() and 0xff
    val width = when (lead) {
        in 0xc2..0xdf -> 2
        in 0xe0..0xef -> 3
        in 0xf0..0xf4 -> 4
        else -> 1
    }
    return if (end - start < width) start else end
}
