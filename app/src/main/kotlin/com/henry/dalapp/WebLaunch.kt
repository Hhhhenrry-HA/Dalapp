package com.henry.dalapp

import com.henry.dalapp.feature.environment.isPrivateIpv4
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A single-use sign-in URL, never part of the saved device. */
internal class WebLaunch private constructor(val address: HttpUrl, private var initial: String?) {
    val root = address.toString()
    val label = root.substringAfter("://").removeSuffix("/").take(40)
    val hasToken get() = initial != null
    fun takeUrl(): String = initial?.also { initial = null } ?: root

    companion object {
        fun parse(input: String): WebLaunch? {
            val raw = input.trim()
            if (raw.isBlank() || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
            val link = when {
                raw.startsWith("https://", true) || raw.startsWith("http://", true) -> raw
                "://" in raw || raw.startsWith('/') || '?' in raw -> return null
                isPrivateIpv4(raw.substringBefore('/').substringBefore(':')) -> "http://$raw"
                else -> "https://$raw"
            }
            val authority = link.substringAfter("://").substringBefore('/').substringBefore('?')
            if (authority.isEmpty() || '@' in authority) return null
            val url = link.toHttpUrlOrNull() ?: return null
            if (url.encodedPath != "/" || url.fragment != null || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            val root = url.newBuilder().query(null).build()
            if (!url.isHttps && !isPrivateIpv4(url.host) && fixtureCatalog(root.toString()) == null) return null
            if (url.query == null) return WebLaunch(root, null)
            if (url.querySize != 1 || url.queryParameter("token").isNullOrBlank()) return null
            return WebLaunch(root, url.toString())
        }
    }
}
