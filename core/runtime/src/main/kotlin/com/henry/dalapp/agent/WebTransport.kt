package com.henry.dalapp.agent

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.nio.charset.Charset
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val WEB_SOURCE_BYTES = 1024 * 1024

/** No transparent replay of a purchased search or a potentially mutating MCP call, even on 503. */
internal class OneShotRequestBody(private val delegate: okhttp3.RequestBody) : okhttp3.RequestBody() {
    override fun contentType() = delegate.contentType()
    override fun contentLength() = delegate.contentLength()
    override fun writeTo(sink: okio.BufferedSink) = delegate.writeTo(sink)
    override fun isOneShot() = true
}

internal class WebText(
    val bytes: ByteArray,
    val truncated: Boolean,
    val html: Boolean,
    val httpCharset: Charset?,
) {
    fun decode(): String = String(bytes, httpCharset ?: Charsets.UTF_8).removePrefix("\uFEFF")
}

private fun ByteArray.looksLikeMarkup(): Boolean {
    var start = if (size >= 3 && this[0] == 0xef.toByte() && this[1] == 0xbb.toByte() && this[2] == 0xbf.toByte()) 3 else 0
    while (start < size && this[start].toInt().toChar().isWhitespace()) start++
    return getOrNull(start) == '<'.code.toByte()
}

internal class WebHttpFailure(val statusCode: Int) : IOException("HTTP $statusCode")

/** Bound the decoded HTTP stream before allocating the string, including gzip and chunked replies. */
internal suspend fun OkHttpClient.webText(request: Request): WebText = suspendCancellableCoroutine { waiting ->
    val call = newCall(request)
    waiting.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = waiting.resumeWithException(e)

        override fun onResponse(call: Call, response: Response) {
            val text = try {
                response.use {
                    // A relay can reflect credentials in error bodies. Only report the status.
                    if (!it.isSuccessful) throw WebHttpFailure(it.code)
                    val body = it.body
                    val type = body.contentType()
                    if (type != null && (type.type in setOf("image", "video", "audio", "font") ||
                            type.subtype in setOf("pdf", "zip", "octet-stream"))) {
                        throw IOException("Unsupported document type: ${type.type}/${type.subtype}")
                    }
                    val source = body.source()
                    val truncated = source.request(WEB_SOURCE_BYTES + 1L)
                    val bytes = if (truncated) source.readByteArray(WEB_SOURCE_BYTES.toLong()) else source.readByteArray()
                    val html = type?.subtype == "html" || type?.subtype == "xhtml+xml" ||
                        (type == null && bytes.looksLikeMarkup())
                    WebText(bytes, truncated, html, type?.charset())
                }
            } catch (e: Exception) {
                waiting.resumeWithException(e)
                return
            }
            waiting.resume(text)
        }
    })
}
