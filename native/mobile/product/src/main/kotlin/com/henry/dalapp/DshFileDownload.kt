package com.henry.dalapp

import android.content.Context
import android.util.Base64
import android.webkit.WebView
import com.henry.dalapp.ui.components.DeliveredFile
import com.henry.dalapp.ui.components.FileDelivery
import com.henry.dalapp.ui.components.FileDeliveryLimit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume

/** The official browser save action hands WebView a same-origin Blob. No HTTP replay is needed. */
internal object DshFileDownload {
    private const val CHUNK_BYTES = 128 * 1024
    private const val TIMEOUT_MS = 60_000L
    private const val WEB_CAPTURE = "__dalappDownloadAnchor"
    private val blobId = Regex("[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}")

    fun trustedDocument(root: HttpUrl, document: String?): Boolean = document?.toHttpUrlOrNull()?.let {
        it.newBuilder().fragment(null).build() == root && it.username.isEmpty() && it.password.isEmpty()
    } == true

    fun accepts(root: HttpUrl, document: String?, target: String): Boolean {
        if (!trustedDocument(root, document) || !target.startsWith("blob:")) return false
        val url = target.removePrefix("blob:").toHttpUrlOrNull() ?: return false
        return url.scheme == root.scheme && url.host == root.host && url.port == root.port &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
            url.encodedPathSegments.singleOrNull()?.matches(blobId) == true && "blob:$url" == target
    }

    /** Correlate the callback with the actual download anchor clicked inside the top document. */
    fun observeAnchors(view: WebView, root: HttpUrl) {
        val origin = JSONObject.quote(root.toString())
        view.evaluateJavascript("""
            (() => {
              if (window !== window.top || location.href.split('#')[0] !== $origin || !window.__DSH_BOOT__ || window.$WEB_CAPTURE) return;
              const capture = window.$WEB_CAPTURE = { latest: null };
              document.addEventListener('click', event => {
                const anchor = event.target instanceof Element ? event.target.closest('a[download]') : null;
                if (anchor?.protocol === 'blob:') {
                  capture.latest = { url: anchor.href, name: anchor.download.slice(0, 512), at: performance.now() };
                }
              }, true);
            })()
        """.trimIndent(), null)
    }

    fun suggestedName(disposition: String?): String {
        // Chromium serializes the Web Download attribute into this field. Decode only RFC 5987 UTF-8.
        val starred = Regex("(?:^|;)\\s*filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
            .find(disposition.orEmpty())?.groupValues?.get(1)?.trim()
        if (starred != null) {
            val parsed = runCatching { java.net.URLDecoder.decode(starred.replace("+", "%2B"), "UTF-8") }.getOrNull()
            if (!parsed.isNullOrBlank()) return FileDelivery.name(parsed)
        }
        val plain = Regex("(?:^|;)\\s*filename\\s*=\\s*(?:\"([^\"]*)\"|([^;]*))", RegexOption.IGNORE_CASE)
            .find(disposition.orEmpty())?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
        return FileDelivery.name(plain.orEmpty())
    }

    suspend fun receive(
        context: Context,
        view: WebView,
        root: HttpUrl,
        target: String,
        name: String,
        mime: String?,
        advertisedBytes: Long,
        active: () -> Boolean,
    ): DeliveredFile {
        if (advertisedBytes > FileDelivery.MAX_BYTES) throw FileDeliveryLimit()
        val slot = JSONObject.quote("__dalappFile_${UUID.randomUUID()}")
        val source = JSONObject.quote(target)
        val origin = JSONObject.quote(root.toString())
        val gate = "window === window.top && location.href.split('#')[0] === $origin && !!window.__DSH_BOOT__"
        suspend fun evaluate(body: String): Any? = withContext(Dispatchers.Main.immediate) {
            if (!active() || !accepts(root, view.url, target)) throw IOException()
            val result = suspendCancellableCoroutine<String?> { continuation ->
                view.evaluateJavascript("(() => { if (!($gate)) return false; $body })()") {
                    if (continuation.isActive) continuation.resume(it)
                }
            }
            if (!active() || !accepts(root, view.url, target)) throw IOException()
            result?.let { JSONTokener(it).nextValue() }
        }
        suspend fun poll(property: String): Any? {
            while (true) {
                val value = evaluate("return window[$slot]?.$property ?? null;")
                if (value != null && value != JSONObject.NULL) return value
                delay(24)
            }
        }
        return try {
            withTimeoutOrNull(TIMEOUT_MS) {
                val webName = evaluate("""
                    const capture = window.$WEB_CAPTURE;
                    const anchor = capture?.latest;
                    if (anchor?.url !== $source || performance.now() - anchor.at > 5000) return false;
                    capture.latest = null;
                    return anchor.name;
                """.trimIndent()) as? String ?: throw IOException()
                if (evaluate("""
                    const state = window[$slot] = {};
                    fetch($source, {credentials:'omit', redirect:'error', referrerPolicy:'no-referrer'})
                      .then(response => {
                        const size = Number(response.headers.get('Content-Length'));
                        if (!response.ok || !Number.isSafeInteger(size) || size < 0 || size > ${FileDelivery.MAX_BYTES}) {
                          state.size = size > ${FileDelivery.MAX_BYTES} ? -2 : -1;
                          return;
                        }
                        return response.blob().then(blob => {
                          if (blob.size !== size) { state.size = -1; return; }
                          state.blob = blob;
                          state.size = size;
                        });
                      }).catch(() => { state.size = -1; });
                    return true;
                """.trimIndent()) != true) throw IOException()
                val bytes = (poll("size") as? Number)?.toLong() ?: throw IOException()
                if (bytes == -2L || bytes > FileDelivery.MAX_BYTES) throw FileDeliveryLimit()
                if (bytes < 0 || (advertisedBytes > 0 && advertisedBytes != bytes)) throw IOException()
                FileDelivery.stage(context, webName.ifBlank { name }, mime) { output ->
                    var offset = 0L
                    while (offset < bytes) {
                        val end = minOf(offset + CHUNK_BYTES, bytes)
                        if (evaluate("""
                            const state = window[$slot];
                            if (!state?.blob) return false;
                            state.chunk = null;
                            const reader = new FileReader();
                            reader.onload = () => { state.chunk = String(reader.result).split(',', 2)[1]; };
                            reader.onerror = () => { state.chunk = false; };
                            reader.readAsDataURL(state.blob.slice($offset, $end));
                            return true;
                        """.trimIndent()) != true) throw IOException()
                        val encoded = poll("chunk") as? String ?: throw IOException()
                        val count = (end - offset).toInt()
                        if (encoded.length != ((count + 2) / 3) * 4) throw IOException()
                        val data = Base64.decode(encoded, Base64.NO_WRAP)
                        if (data.size != count) throw IOException()
                        output.write(data)
                        offset = end
                    }
                }
            } ?: throw IOException()
        } finally {
            // Run on the original document only. A navigation disposes its frame and Blob itself.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
                if (active() && trustedDocument(root, view.url)) {
                    view.evaluateJavascript("if ($gate) delete window[$slot];", null)
                }
            }
        }
    }
}
