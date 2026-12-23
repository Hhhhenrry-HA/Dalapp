package com.henry.dalapp.env.office

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val MIB = 1024 * 1024
private const val MAX_PARTS = 2048
private const val MAX_EXPANDED = 64 * MIB
internal const val MAX_XML_BYTES = 2 * MIB

internal class LimitedBytes(private val limit: Int) : ByteArrayOutputStream() {
    override fun write(b: Int) {
        if (size() >= limit) failOffice("size_limit")
        super.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len > limit - size()) failOffice("size_limit")
        super.write(b, off, len)
    }
}

/** Ordinary, single-disk OPC ZIPs only. Nothing is extracted, and opaque media is never held inflated. */
internal class OfficeArchive(private val bytes: ByteArray) {
    private data class Entry(val name: String, val method: Int, val offset: Int, val packed: Int, val size: Int, val crc: Long)
    private val entries = linkedMapOf<String, Entry>()
    private var readBudget = MAX_EXPANDED.toLong()
    private val buffer = ByteArray(16 * 1024)

    init {
        if (bytes.size > OfficeDocuments.MAX_BYTES) failOffice("size_limit")
        index()
        for (entry in entries.values) {
            if (entry.name.endsWith(".xml", true) || entry.name.endsWith(".rels", true)) {
                // Reject DTDs even in untouched slides, notes and custom XML. Do not load their DOMs.
                safeXmlSource(inflateXml(entry))
            } else stream(entry, null)
        }
    }

    operator fun contains(name: String) = name in entries
    fun hasContent(name: String) = (entries[name]?.size ?: 0) > 0

    fun xml(name: String): org.w3c.dom.Document = parseXml(xmlBytes(name))

    fun xmlBytes(name: String): ByteArray {
        val entry = entries[name] ?: failOffice("missing_part")
        readBudget -= entry.size
        if (readBudget < 0) failOffice("size_limit")
        return inflateXml(entry)
    }

    private fun inflateXml(entry: Entry): ByteArray {
        if (entry.size > MAX_XML_BYTES) failOffice("size_limit")
        val out = LimitedBytes(MAX_XML_BYTES)
        stream(entry, out)
        return out.toByteArray()
    }

    fun rewrite(changes: Map<String, ByteArray>): ByteArray {
        if (changes.isEmpty() || !entries.keys.containsAll(changes.keys)) failOffice("missing_part")
        val out = LimitedBytes(OfficeDocuments.MAX_BYTES)
        ZipOutputStream(out).use { zip ->
            for ((name, entry) in entries) {
                zip.putNextEntry(ZipEntry(name))
                val replacement = changes[name]
                if (replacement != null) zip.write(replacement) else stream(entry, zip)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    fun verifyCopy(other: OfficeArchive, changes: Map<String, ByteArray>) {
        if (entries.keys != other.entries.keys) failOffice("verification_failed")
        for ((key, entry) in entries) {
            val copy = other.entries.getValue(key)
            val changed = changes[key]
            if (changed == null) {
                if (entry.size != copy.size || entry.crc != copy.crc) failOffice("verification_failed")
            } else if (!other.inflateXml(copy).contentEquals(changed)) failOffice("verification_failed")
        }
    }

    private fun stream(entry: Entry, out: OutputStream?) {
        val crc = CRC32()
        if (entry.method == ZipEntry.STORED) {
            crc.update(bytes, entry.offset, entry.size)
            out?.write(bytes, entry.offset, entry.size)
        } else {
            val inflater = Inflater(true)
            try {
                // Raw zlib can require a look-ahead byte. The following descriptor, entry,
                // or central directory always supplies one; it must remain unconsumed.
                inflater.setInput(bytes, entry.offset, entry.packed + 1)
                var count = 0
                while (!inflater.finished()) {
                    val n = inflater.inflate(buffer)
                    if (n == 0 && !inflater.finished()) failOffice("invalid_zip")
                    count += n
                    if (count > entry.size) failOffice("invalid_zip")
                    crc.update(buffer, 0, n)
                    out?.write(buffer, 0, n)
                }
                if (count != entry.size || inflater.remaining != 1) failOffice("invalid_zip")
            } finally {
                inflater.end()
            }
        }
        if (crc.value != entry.crc) failOffice("invalid_zip")
    }

    // ZipInputStream alone accepts truncated central directories and can disagree with Office
    // about names and duplicate entries. Cross-check both headers before expanding a single byte.
    private fun index() {
        val end = (bytes.size - 22 downTo maxOf(0, bytes.size - 22 - 65535)).firstOrNull {
            u32(it) == 0x06054b50L && it + 22 + u16(it + 20) == bytes.size
        } ?: failOffice("invalid_zip")
        if (u32(end + 4) != 0L || u16(end + 8) != u16(end + 10)) failOffice("invalid_zip")
        val count = u16(end + 10)
        if (count !in 1..MAX_PARTS) failOffice("size_limit")
        val start = length(end + 16)
        if (start + u32(end + 12) != end.toLong()) failOffice("invalid_zip")
        var at = start
        var expanded = 0L
        val localEnds = sortedMapOf<Int, Int>()
        val names = hashSetOf<String>()
        repeat(count) {
            if (at > end - 46 || u32(at) != 0x02014b50L || u16(at + 34) != 0) failOffice("invalid_zip")
            val flags = u16(at + 8)
            val method = u16(at + 10)
            if ((flags and 0x080e.inv()) != 0 || (method != ZipEntry.DEFLATED && method != ZipEntry.STORED)) {
                failOffice("unsupported_zip")
            }
            val nameSize = u16(at + 28)
            val next = at + 46 + nameSize + u16(at + 30) + u16(at + 32)
            if (next > end || nameSize !in 1..768) failOffice("invalid_zip")
            val name = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, at + 46, nameSize)).toString()
            if (!safePartName(name.removeSuffix("/")) || !names.add(name.lowercase(Locale.ROOT))) failOffice("unsafe_part")
            val canonical = name.lowercase(Locale.ROOT)
            if (canonical.startsWith("_xmlsignatures/") || canonical.endsWith("/vbaproject.bin")) failOffice("unsupported_document")
            val packed = length(at + 20)
            val size = length(at + 24)
            expanded += size
            if (expanded > MAX_EXPANDED || size > 32 * MIB || (size > 256 * 1024 && size > packed * 200L)) {
                failOffice("size_limit")
            }
            if ((method == ZipEntry.STORED && packed != size) || (name.endsWith('/') && size != 0)) failOffice("invalid_zip")
            val local = length(at + 42)
            if (local > start - 30 || u32(local) != 0x04034b50L || u16(local + 6) != flags ||
                u16(local + 8) != method || u16(local + 26) != nameSize) failOffice("invalid_zip")
            val data = local + 30 + nameSize + u16(local + 28)
            if (data > start - packed) failOffice("invalid_zip")
            for (i in 0 until nameSize) if (bytes[local + 30 + i] != bytes[at + 46 + i]) failOffice("invalid_zip")
            val crc = u32(at + 16)
            var stop = data + packed
            val sizes = if ((flags and 8) == 0) local + 14 else {
                val descriptor = if (u32(stop) == 0x08074b50L) stop + 4 else stop
                stop = descriptor + 12
                descriptor
            }
            if (stop > start || u32(sizes) != crc || u32(sizes + 4) != packed.toLong() ||
                u32(sizes + 8) != size.toLong() || localEnds.put(local, stop) != null) failOffice("invalid_zip")
            entries[name] = Entry(name, method, data, packed, size, crc)
            at = next
        }
        if (at != end) failOffice("invalid_zip")
        var cursor = 0
        for ((offset, stop) in localEnds) {
            if (offset != cursor) failOffice("invalid_zip")
            cursor = stop
        }
        if (cursor != start) failOffice("invalid_zip")
    }

    private fun u16(pos: Int): Int = (bytes[pos].toInt() and 255) or ((bytes[pos + 1].toInt() and 255) shl 8)
    private fun u32(pos: Int): Long = u16(pos).toLong() or (u16(pos + 2).toLong() shl 16)
    private fun length(pos: Int): Int {
        val value = u32(pos)
        if (value > 64L * MIB) failOffice("size_limit")
        return value.toInt()
    }
}

internal fun safePartName(name: String): Boolean =
    name.length in 1..768 && name.none { it.isISOControl() || it in "\\:?#" } &&
        name.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
        !encodedUnsafe.containsMatchIn(name)

private val encodedUnsafe = Regex("%(?:2e|2f|5c|00|25|3a)", RegexOption.IGNORE_CASE)
