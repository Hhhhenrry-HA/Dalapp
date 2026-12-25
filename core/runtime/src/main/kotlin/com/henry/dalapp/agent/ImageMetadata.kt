package com.henry.dalapp.agent

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

const val INVALID_IMAGE = "The image could not be decoded."

/** Container metadata shared by workspace snapshots and the original, unmodified service outputs. */
data class ImageMetadata(val animated: Boolean = false, val orientation: Int = 1, val hasAlpha: Boolean = false)

fun inspectImage(bytes: ByteArray, format: ImageFileFormat): ImageMetadata = when (format) {
    ImageFileFormat.GIF -> gifMetadata(bytes)
    ImageFileFormat.JPEG -> {
        require(bytes.matchesSignature(bytes.size - 2, "\u00ff\u00d9")) { INVALID_IMAGE }
        ImageMetadata(orientation = jpegOrientation(bytes))
    }
    ImageFileFormat.PNG, ImageFileFormat.WEBP -> chunkMetadata(bytes, webp = format == ImageFileFormat.WEBP)
}

/** Count complete image descriptors, not 0x2c bytes inside compressed data. */
private fun gifMetadata(bytes: ByteArray): ImageMetadata {
    var pos = 6
    fun skip(n: Int) {
        require(n <= bytes.size - pos) { INVALID_IMAGE }
        pos += n
    }
    fun next(): Int {
        skip(1)
        return bytes[pos - 1].toInt() and 0xff
    }
    fun dimension() = next() + (next() shl 8)
    fun palette(flags: Int) {
        if (flags and 0x80 != 0) skip(3 * (2 shl (flags and 7)))
    }
    fun blocks() {
        while (true) {
            val n = next()
            if (n == 0) return
            skip(n)
        }
    }
    require(dimension() > 0 && dimension() > 0) { INVALID_IMAGE }
    val flags = next()
    skip(2)
    palette(flags)
    var frames = 0
    var alpha = false
    while (true) {
        when (next()) {
            0x3b -> {
                require(frames > 0 && pos == bytes.size) { INVALID_IMAGE }
                return ImageMetadata(animated = frames > 1, hasAlpha = alpha)
            }
            0x21 -> if (next() == 0xf9) {
                require(next() == 4) { INVALID_IMAGE }
                if (next() and 1 != 0) alpha = true
                skip(3)
                require(next() == 0) { INVALID_IMAGE }
            } else blocks()
            0x2c -> {
                skip(4)
                require(dimension() > 0 && dimension() > 0) { INVALID_IMAGE }
                palette(next())
                require(next() in 2..8 && pos < bytes.size && bytes[pos].toInt() != 0) { INVALID_IMAGE }
                blocks()
                frames++
            }
            else -> throw IllegalArgumentException(INVALID_IMAGE)
        }
    }
}

/** Only the JPEG application segments before the scan can carry the orientation to apply. */
private fun jpegOrientation(bytes: ByteArray): Int {
    var orientation = 1
    var frame = false
    var index = 2
    while (index < bytes.size && bytes[index].toInt() and 0xff == 0xff) {
        // FF fill bytes may precede any marker.
        do { index++ } while (index < bytes.size && bytes[index].toInt() and 0xff == 0xff)
        require(index < bytes.size) { INVALID_IMAGE }
        val marker = bytes[index++].toInt() and 0xff
        require(marker != 0xd9) { INVALID_IMAGE }
        if (marker == 0x01 || marker in 0xd0..0xd7) continue
        require(bytes.size - index >= 2) { INVALID_IMAGE }
        val length = ((bytes[index].toInt() and 0xff) shl 8) or (bytes[index + 1].toInt() and 0xff)
        require(length in 2..(bytes.size - index)) { INVALID_IMAGE }
        if (marker == 0xda) {
            require(frame && length >= 6 && index + length < bytes.size - 2) { INVALID_IMAGE }
            return orientation
        }
        if (marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
            require(length >= 11 && length == 8 + 3 * (bytes[index + 7].toInt() and 0xff) &&
                (bytes[index + 5].toInt() != 0 || bytes[index + 6].toInt() != 0)) { INVALID_IMAGE }
            frame = true
        }
        if (marker == 0xe1 && length >= 8 && bytes.matchesSignature(index + 2, "Exif\u0000\u0000")) {
            orientation = exifOrientation(bytes, index + 8, index + length)
        }
        index += length
    }
    throw IllegalArgumentException(INVALID_IMAGE)
}

/** Inspect PNG (big-endian) or WebP RIFF (little-endian) chunk boundaries without loading image data. */
private fun chunkMetadata(bytes: ByteArray, webp: Boolean): ImageMetadata {
    val buffer = ByteBuffer.wrap(bytes).order(if (webp) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
    if (webp) require(buffer.getInt(4) == bytes.size - 8) { INVALID_IMAGE }
    var position = if (webp) 12 else 8
    var animationHeader = false
    var frames = 0
    var orientation = 1
    var hasPixels = false
    var hasAlpha = false
    val overhead = if (webp) 8 else 12 // WebP chunks have optional padding; PNG chunks have a CRC.
    val crc = if (webp) null else CRC32()
    while (position <= bytes.size - overhead) {
        val length = buffer.getInt(position + if (webp) 4 else 0)
        val type = position + if (webp) 0 else 4
        val payload = position + 8
        require(length in 0..(bytes.size - position - overhead)) { INVALID_IMAGE }
        val end = payload + length
        if (crc != null) {
            crc.reset()
            crc.update(bytes, type, length + 4)
            require(crc.value.toInt() == buffer.getInt(end)) { INVALID_IMAGE }
        }
        when {
            !webp && position == 8 -> {
                require(bytes.matchesSignature(type, "IHDR") && length == 13 &&
                    buffer.getInt(payload) > 0 && buffer.getInt(payload + 4) > 0) { INVALID_IMAGE }
                val color = bytes[payload + 9].toInt()
                hasAlpha = color == 4 || color == 6
            }
            !webp && bytes.matchesSignature(type, "tRNS") -> hasAlpha = length > 0
            !webp && bytes.matchesSignature(type, "IDAT") && length > 0 -> hasPixels = true
            webp && bytes.matchesSignature(type, "VP8 ") -> {
                require(length > 10 && bytes.matchesSignature(payload + 3, "\u009d\u0001\u002a")) { INVALID_IMAGE }
                hasPixels = true
            }
            webp && bytes.matchesSignature(type, "VP8L") -> {
                require(length > 5 && bytes[payload].toInt() == 0x2f) { INVALID_IMAGE }
                hasPixels = true
                hasAlpha = hasAlpha || bytes[payload + 4].toInt() and 0x10 != 0
            }
            webp && bytes.matchesSignature(type, "VP8X") -> {
                require(length == 10) { INVALID_IMAGE }
                hasAlpha = bytes[payload].toInt() and 0x10 != 0
            }
            webp && bytes.matchesSignature(type, "ANIM") -> {
                require(length == 6) { INVALID_IMAGE }
                animationHeader = true
            }
            webp && bytes.matchesSignature(type, "ANMF") -> {
                require(animationHeader && length > 24) { INVALID_IMAGE }
                frames++
                hasPixels = true
            }
            !webp && bytes.matchesSignature(type, "acTL") -> animationHeader = length == 8
            !webp && bytes.matchesSignature(type, "fcTL") && animationHeader && length == 26 -> frames++
            !webp && bytes.matchesSignature(type, "IEND") -> {
                require(hasPixels && length == 0 && end + 4 == bytes.size) { INVALID_IMAGE }
                return ImageMetadata(frames > 1, orientation, hasAlpha)
            }
            bytes.matchesSignature(type, if (webp) "EXIF" else "eXIf") -> {
                val tiff = if (webp && length >= 6 && bytes.matchesSignature(payload, "Exif\u0000\u0000")) payload + 6 else payload
                orientation = exifOrientation(bytes, tiff, end)
            }
        }
        position += overhead + length + if (webp) (length and 1) else 0
    }
    require(webp && hasPixels && position == bytes.size) { INVALID_IMAGE }
    return ImageMetadata(frames > 1, orientation, hasAlpha)
}

/** IFD0 orientation is one inline SHORT in TIFF. Malformed optional metadata is not trusted. */
private fun exifOrientation(bytes: ByteArray, start: Int, end: Int): Int {
    if (end - start < 8) return 1
    val order = when {
        bytes.matchesSignature(start, "II") -> ByteOrder.LITTLE_ENDIAN
        bytes.matchesSignature(start, "MM") -> ByteOrder.BIG_ENDIAN
        else -> return 1
    }
    val tiff = ByteBuffer.wrap(bytes, start, end - start).slice().order(order)
    fun ushort(position: Int) = tiff.getShort(position).toInt() and 0xffff
    if (ushort(2) != 42) return 1
    val ifd = tiff.getInt(4)
    if (ifd !in 8..(tiff.limit() - 2)) return 1
    val entries = ushort(ifd)
    if (entries > (tiff.limit() - ifd - 2) / 12) return 1
    for (i in 0 until entries) {
        val entry = ifd + 2 + i * 12
        if (ushort(entry) == 0x112 && ushort(entry + 2) == 3 && tiff.getInt(entry + 4) == 1) {
            return ushort(entry + 8).takeIf { it in 1..8 } ?: 1
        }
    }
    return 1
}
