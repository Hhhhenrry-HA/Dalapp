package com.henry.dalapp.agent

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val MAX_NOVELAI_FRAME_BYTES = 64 * 1024 * 1024

/**
 * 极简零依赖 MessagePack 解包器，用于解析 NovelAI V5 长度前缀流（`/ai/generate-image-stream`）。
 * 支持规范内全部常用类型（nil/bool/int/uint/float/str/bin/ext/array/map）。
 */
internal object MsgPackDecoder {

    fun decode(bytes: ByteArray): Any? = Reader(bytes).readValue()

    /**
     * 读取 4 字节大端长度前缀的 MessagePack 事件流，跳过中间预览帧，
     * 返回首个 `event_type == "final"` 且 `samp_ix == 0` 的原始图片字节。
     */
    fun extractNovelAiFinalPng(input: InputStream): ByteArray {
        val lenBuf = ByteArray(4)
        while (true) {
            val first = input.read()
            if (first < 0) break
            lenBuf[0] = first.toByte()
            readFully(input, lenBuf, 1, 3)
            val length = ByteBuffer.wrap(lenBuf).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFF_FFFFL
            if (length <= 0L || length > MAX_NOVELAI_FRAME_BYTES) {
                throw IOException("NovelAI 流帧长度异常：$length")
            }
            val frame = ByteArray(length.toInt())
            readFully(input, frame, 0, frame.size)
            val event = decode(frame) as? Map<*, *> ?: throw IOException("NovelAI 事件格式无效")
            val eventType = event["event_type"]
            if (eventType == "error") throw ImageServiceFailure("NovelAI 未能完成绘图，未自动重试。")
            if (event["samp_ix"]?.toString() != "0") throw ImageServiceFailure("NovelAI 返回的图片编号与请求不符。")
            when (eventType) {
                "intermediate" -> continue
                "final" -> return event["image"] as? ByteArray ?: throw ImageServiceFailure("NovelAI 没有返回最终图片。")
                else -> throw ImageServiceFailure("NovelAI 返回了无法识别的绘图结果。")
            }
        }
        throw IOException("NovelAI 响应流结束但未收到完整成图")
    }

    private fun readFully(input: InputStream, buf: ByteArray, offset: Int, len: Int) {
        var off = offset
        var rem = len
        while (rem > 0) {
            val n = input.read(buf, off, rem)
            if (n < 0) throw EOFException("NovelAI 响应流提前中断")
            off += n
            rem -= n
        }
    }

    private class Reader(private val data: ByteArray) {
        private var pos = 0

        fun readValue(): Any? {
            val b = readU8()
            return when {
                b <= 0x7f -> b.toLong()
                b in 0x80..0x8f -> readMap(b and 0x0f)
                b in 0x90..0x9f -> readArray(b and 0x0f)
                b in 0xa0..0xbf -> readStr(b and 0x1f)
                b >= 0xe0 -> b.toByte().toLong()
                else -> when (b) {
                    0xc0 -> null
                    0xc2 -> false
                    0xc3 -> true
                    0xc4 -> readBytes(readU8())
                    0xc5 -> readBytes(readU16())
                    0xc6 -> readBytes(readLen32())
                    0xc7 -> readExt(readU8())
                    0xc8 -> readExt(readU16())
                    0xc9 -> readExt(readLen32())
                    0xca -> Float.fromBits(readI32()).toDouble()
                    0xcb -> Double.fromBits(readI64())
                    0xcc -> readU8().toLong()
                    0xcd -> readU16().toLong()
                    0xce -> readI32().toLong() and 0xFFFF_FFFFL
                    0xcf -> readI64()
                    0xd0 -> readU8().toByte().toLong()
                    0xd1 -> readU16().toShort().toLong()
                    0xd2 -> readI32().toLong()
                    0xd3 -> readI64()
                    0xd4 -> readExt(1)
                    0xd5 -> readExt(2)
                    0xd6 -> readExt(4)
                    0xd7 -> readExt(8)
                    0xd8 -> readExt(16)
                    0xd9 -> readStr(readU8())
                    0xda -> readStr(readU16())
                    0xdb -> readStr(readLen32())
                    0xdc -> readArray(readU16())
                    0xdd -> readArray(readLen32())
                    0xde -> readMap(readU16())
                    0xdf -> readMap(readLen32())
                    else -> throw IOException("不支持的 MessagePack 类型字节：0x${b.toString(16)}")
                }
            }
        }

        private fun readExt(len: Int): ByteArray {
            readU8() // type byte
            return readBytes(len)
        }

        private fun readArray(count: Int): List<Any?> {
            if (count > data.size - pos) throw EOFException("MessagePack 数组截断")
            return List(count) { readValue() }
        }

        private fun readMap(count: Int): Map<Any?, Any?> {
            if (count > (data.size - pos) / 2) throw EOFException("MessagePack 对象截断")
            val map = LinkedHashMap<Any?, Any?>(count)
            repeat(count) {
                val k = readValue()
                val v = readValue()
                map[k] = v
            }
            return map
        }

        private fun readStr(len: Int): String = String(readBytes(len), Charsets.UTF_8)

        private fun readBytes(len: Int): ByteArray {
            if (len < 0 || pos + len > data.size) throw EOFException("MessagePack 数据截断")
            val out = data.copyOfRange(pos, pos + len)
            pos += len
            return out
        }

        private fun readU8(): Int {
            if (pos >= data.size) throw EOFException("MessagePack 数据截断")
            return data[pos++].toInt() and 0xFF
        }

        private fun readU16(): Int = (readU8() shl 8) or readU8()

        private fun readI32(): Int =
            (readU8() shl 24) or (readU8() shl 16) or (readU8() shl 8) or readU8()

        private fun readLen32(): Int {
            val v = readI32()
            if (v < 0 || v > MAX_NOVELAI_FRAME_BYTES) throw IOException("MessagePack 长度异常：$v")
            return v
        }

        private fun readI64(): Long =
            ((readI32().toLong() and 0xFFFF_FFFFL) shl 32) or (readI32().toLong() and 0xFFFF_FFFFL)
    }
}
