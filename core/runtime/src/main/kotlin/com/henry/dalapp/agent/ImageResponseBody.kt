package com.henry.dalapp.agent

import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import okio.source
import java.util.zip.ZipInputStream

private const val MAX_RESPONSE_BYTES = 128L * 1024 * 1024

internal fun Source.limitedImageSource(): BufferedSource = object : ForwardingSource(this) {
    private var remaining = MAX_RESPONSE_BYTES
    override fun read(sink: Buffer, byteCount: Long): Long {
        val count = super.read(sink, minOf(byteCount, remaining + 1))
        if (count > remaining) throw ImageServiceFailure("绘图响应过大。")
        if (count > 0) remaining -= count
        return count
    }
}.buffer()

/** V3/V4 may return a raw image or a ZIP. Never materialize archive paths on disk. */
internal fun readNovelImage(source: Source): ByteArray {
    val raw = source.limitedImageSource()
    if (!raw.request(4) || raw.peek().readInt() != 0x504b0304) return raw.readByteArray()
    ZipInputStream(raw.inputStream()).use { zip ->
        // One shared decompression budget covers skipped metadata and the selected image.
        val decoded = zip.source().limitedImageSource()
        while (true) {
            val entry = zip.nextEntry ?: throw ImageServiceFailure("NovelAI 返回的压缩包中没有图片。")
            if (!entry.isDirectory && entry.name.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg", "webp")) {
                return decoded.readByteArray()
            }
            while (!decoded.exhausted()) decoded.skip(decoded.buffer.size)
        }
    }
}
