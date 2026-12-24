package com.henry.dalapp.network

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

private const val CHUNKED = -1L
internal class DirectHead(val bytes: ByteArray, val bodySize: Long?)

private fun InputStream.line(limit: Int): String {
    val line = ByteArrayOutputStream()
    while (line.size() < limit) {
        val byte = read()
        if (byte == 13 && read() == 10) return line.toString("ISO-8859-1")
        if (byte < 32 && byte != 9 || byte == 127) throw IOException()
        line.write(byte)
    }
    throw IOException()
}

/** Only consumed on a direct connection. CONNECT headers are local to the proxy; in particular
 * neither browser credentials for the proxy nor the CONNECT request itself reach the peer.
 * The caller keeps using the same buffered stream, including any pipelined TLS bytes. */
internal fun GatewayTarget.directHead(input: InputStream): DirectHead? {
    val fields = mutableListOf<Pair<String, String>>()
    var remaining = 64 * 1024
    while (true) {
        val field = input.line(remaining)
        remaining -= field.length + 2
        if (field.isEmpty()) break
        val key = field.substringBefore(':').lowercase(Locale.ROOT)
        if (':' !in field || !headerName.matches(key) || fields.size >= 256) throw IOException()
        fields += key to field
    }
    if (tunnel) return null
    val connection = fields.filter { it.first == "connection" }.flatMap { (_, field) ->
        field.substringAfter(':').lowercase(Locale.ROOT).split(',').map { it.trim() }
    }.toSet()
    val upgrade = "upgrade" in connection && fields.any { it.first == "upgrade" }
    val framing = fields.filter { it.first == "content-length" || it.first == "transfer-encoding" }
    if (framing.size > 1 || framing.any { it.first in connection }) throw IOException()
    val size = framing.singleOrNull()?.let { (key, field) ->
        val value = field.substringAfter(':').trim()
        if (key == "content-length") {
            if (!value.all { it in '0'..'9' }) throw IOException()
            value.toLongOrNull() ?: throw IOException()
        } else if (value.equals("chunked", true)) CHUNKED else throw IOException()
    } ?: 0L
    val bytes = buildString {
        append(originLine)
        append("Host: ").append(if (':' in host) "[$host]" else host)
        if (port != 80) append(':').append(port)
        append("\r\n")
        for ((key, field) in fields) {
            if (key.startsWith("proxy-") || key in hopHeaders || key in connection && key != "upgrade") continue
            if (key == "upgrade" && !upgrade) continue
            append(field).append("\r\n")
        }
        // A proxy connection may serve more than one origin. Never reuse a plaintext decision
        // for the next request. An upgraded WebSocket is instead one dedicated tunnel.
        append(if (upgrade) "Connection: Upgrade\r\n\r\n" else "Connection: close\r\n\r\n")
    }.toByteArray(Charsets.ISO_8859_1)
    return DirectHead(bytes, size.takeUnless { upgrade })
}

/** Never relay another proxy request to the first origin, even if it ignores Connection: close. */
internal fun copyHttpBody(size: Long, input: InputStream, output: OutputStream, activity: () -> Unit) {
    val buffer = ByteArray(32 * 1024)
    fun copyExactly(length: Long) {
        var remaining = length
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read < 0) throw IOException()
            output.write(buffer, 0, read)
            activity()
            remaining -= read
        }
    }
    if (size != CHUNKED) return copyExactly(size)
    fun writeLine(value: String) = output.write("$value\r\n".toByteArray(Charsets.ISO_8859_1))
    while (true) {
        val line = input.line(8192)
        val hex = line.substringBefore(';')
        if (hex.any { it !in "0123456789abcdefABCDEF" }) throw IOException()
        val length = hex.toLongOrNull(16) ?: throw IOException()
        writeLine(line)
        if (length == 0L) break
        copyExactly(length)
        if (input.line(2).isNotEmpty()) throw IOException()
        writeLine("")
    }
    var remaining = 16 * 1024
    while (true) {
        val trailer = input.line(remaining)
        if (trailer.isEmpty()) return writeLine("")
        remaining -= trailer.length + 2
        val key = trailer.substringBefore(':').lowercase(Locale.ROOT)
        if (':' !in trailer || !headerName.matches(key) || key in hopHeaders || key.startsWith("proxy-") ||
            key == "content-length" || key == "transfer-encoding") throw IOException()
        writeLine(trailer)
    }
}

private val headerName = Regex("[a-z0-9!#$%&'*+.^_`|~-]+")
private val hopHeaders = setOf("host", "connection", "keep-alive", "te")
internal val tunnelReady = "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII)
internal val singleRequest = "Proxy-Connection: close\r\n".toByteArray(Charsets.US_ASCII)
