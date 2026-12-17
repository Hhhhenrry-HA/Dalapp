package com.henry.dalapp

/** State for the main document only. DSH owns synchronization and delivery. */
internal sealed interface DeviceDocumentState {
    data object Loading : DeviceDocumentState
    data object Displayed : DeviceDocumentState
    data class Failed(val status: Int, val reconnectDelayMillis: Long? = null) : DeviceDocumentState
    data object RendererGone : DeviceDocumentState
}

/** Only an uncommitted, ordinary first root GET may be replayed by the host. */
internal class InitialRootReconnect(
    private val root: String,
    initialUrl: String,
    hasCredentials: Boolean,
) {
    private var eligible = !hasCredentials && initialUrl == root && isRoot(root)
    private var starts = 0

    fun pageStarted(url: String) {
        if (url != root || starts++ > 0) disable()
    }

    fun disable() { eligible = false }

    fun delayMillis(
        status: Int,
        requestUrl: String,
        method: String,
        redirected: Boolean,
        requestHeaders: Map<String, String>,
        responseHeaders: Map<String, String>,
        retries: Int,
        nowMillis: Long,
    ): Long? {
        if (requestUrl != root || method != "GET" || redirected || requestHeaders.keys.any {
                it.equals("Authorization", true) || it.equals("Proxy-Authorization", true)
            }) disable()
        if (!eligible || retries !in 0..2 || status !in TRANSIENT_ERRORS) return null
        val backoff = 1_000L shl retries
        val retryAfter = responseHeaders.entries.firstOrNull { it.key.equals("Retry-After", true) }?.value
        val delay = if (retryAfter == null) backoff else {
            val requested = retryAfterMillis(retryAfter, nowMillis) ?: return null
            maxOf(backoff, requested)
        }
        return delay.takeIf { it <= 30_000L }
    }

    private fun isRoot(url: String): Boolean = runCatching {
        val uri = java.net.URI(url)
        uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.rawPath == "/" &&
            uri.rawQuery == null && uri.rawFragment == null && uri.rawUserInfo == null
    }.getOrDefault(false)

    private fun retryAfterMillis(header: String, nowMillis: Long): Long? {
        val value = header.trim()
        if (value.isEmpty()) return null
        if (value.all { it in '0'..'9' }) {
            val seconds = value.toLongOrNull() ?: return null
            if (seconds > 30L) return null
            return seconds * 1_000L
        }
        return runCatching {
            val at = java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli()
            val difference = Math.subtractExact(at, nowMillis)
            difference.coerceAtLeast(0L).takeIf { it <= 30_000L }
        }.getOrNull()
    }

    private companion object {
        // WebView error codes: host lookup, connect, IO and timeout. Never TLS/auth/redirect.
        val TRANSIENT_ERRORS = setOf(500, 502, 503, 504, -2, -6, -7, -8)
    }
}

internal fun canReconnectInitialRoot(
    plainLaunch: Boolean, hadPage: Boolean, visible: Boolean, resumed: Boolean, online: Boolean?, retries: Int,
): Boolean = plainLaunch && !hadPage && visible && resumed && online != false && retries in 0..2
