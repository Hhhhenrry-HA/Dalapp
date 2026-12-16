package com.henry.dalapp

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A single-use sign-in URL, never part of the saved device. */
internal class WebLaunch private constructor(val root: String, private var initial: String?) {
    val label = root.substringAfter("://").removeSuffix("/").take(40)
    val hasToken get() = initial != null
    fun takeUrl(): String = initial?.also { initial = null } ?: root

    companion object {
        private fun isLanAddress(host: String): Boolean {
            val octets = host.split('.')
            if (octets.size != 4) return false
            val parts = octets.map { part ->
                val value = part.toIntOrNull() ?: return false
                if (value !in 0..255 || value.toString() != part) return false
                value
            }
            return parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) ||
                (parts[0] == 192 && parts[1] == 168)
        }

        fun parse(input: String): WebLaunch? {
            val raw = input.trim()
            if (raw.isBlank() || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
            val link = when {
                raw.startsWith("https://", true) || raw.startsWith("http://", true) -> raw
                "://" in raw || raw.startsWith('/') || '?' in raw -> return null
                isLanAddress(raw.substringBefore('/').substringBefore(':')) -> "http://$raw"
                else -> "https://$raw"
            }
            val authority = link.substringAfter("://").substringBefore('/').substringBefore('?')
            if (authority.isEmpty() || '@' in authority) return null
            val url = link.toHttpUrlOrNull() ?: return null
            if (url.encodedPath != "/" || url.fragment != null || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            val root = url.newBuilder().query(null).build().toString()
            if (!url.isHttps && !isLanAddress(url.host) && fixtureCatalog(root) == null) return null
            if (url.query == null) return WebLaunch(root, null)
            if (url.querySize != 1 || url.queryParameter("token").isNullOrBlank()) return null
            return WebLaunch(root, url.toString())
        }
    }
}
