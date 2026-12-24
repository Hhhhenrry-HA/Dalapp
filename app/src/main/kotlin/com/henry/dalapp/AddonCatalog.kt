package com.henry.dalapp

import com.henry.dalapp.update.SemVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

// Format 2 supports inclusive lower / exclusive upper SemVer intervals.
// As in npm, prereleases must share a core version with a prerelease bound.
private const val NUM = "(?:0|[1-9][0-9]{0,8})"
private const val CORE = "$NUM[.]$NUM[.]$NUM"
private const val ID = "(?:$NUM|[a-zA-Z-][a-zA-Z0-9-]*)"
private const val VERSION = "$CORE(?:-$ID(?:[.]$ID)*)?"
private val rangePattern = Regex(">=($VERSION) <($VERSION)")
private val hostPattern = Regex("$VERSION(?:[+][a-zA-Z0-9-]+(?:[.][a-zA-Z0-9-]+)*)?")

private fun intervalMatches(rule: String, host: String): Boolean {
    if (host.length > 128 || !hostPattern.matches(host)) return false
    val (min, max) = rangePattern.matchEntire(rule)?.destructured ?: return false
    val release = host.substringBefore('+')
    if ('-' in release) {
        val prefix = release.substringBefore('-') + "-"
        if (!min.startsWith(prefix) && !max.startsWith(prefix)) return false
    }
    val version = SemVersion(release)
    return version >= SemVersion(min) && version < SemVersion(max)
}

@Serializable
internal data class Addon(
    val name: String, val version: String, val dsh: List<String>,
    val title: Map<String, String>, val description: Map<String, String>,
    val recommended: Boolean, val file: String, val sha256: String,
) {
    fun compatible(release: String) = dsh.any { if (it.startsWith(">=")) intervalMatches(it, release) else it == release }
}

@Serializable
internal data class AddonCatalog(val format: Int, val plugins: List<Addon>) {
    companion object {
        private val packageName = Regex("@hhhhenrry/dsh-plugin-[a-z0-9-]{1,64}")
        private val digest = Regex("[0-9a-f]{64}")
        private val release = Regex("[0-9]+[.][0-9]+[.][0-9]+(?:-[a-zA-Z0-9.-]+)?")
        fun parse(input: String): AddonCatalog {
            val catalog = Json.decodeFromString<AddonCatalog>(input)
            val plugins = catalog.plugins
            require(catalog.format in 1..2 && plugins.size in 1..64 && plugins.distinctBy { it.name }.size == plugins.size)
            for (p in plugins) {
                require(packageName.matches(p.name) && release.matches(p.version) && digest.matches(p.sha256))
                require(p.dsh.size in 1..64 && p.dsh.all { rule ->
                    if (release.matches(rule)) true else {
                        val bounds = if (catalog.format == 2 && rule.length <= 128) rangePattern.matchEntire(rule) else null
                        bounds != null && SemVersion(bounds.groupValues[1]) < SemVersion(bounds.groupValues[2])
                    }
                })
                require(p.file == "${p.name.drop(1).replace('/', '-')}-${p.version}-${p.sha256}.tgz")
                require(p.title.getValue("zh").length in 1..64 && p.description.getValue("zh").length in 1..300)
            }
            return catalog
        }
    }
}

// Catalog requests never share the browser's DSH authentication or accept redirects.
internal object AddonSource {
    private val client = com.henry.dalapp.network.NetworkRoute.httpBuilder().followRedirects(false).followSslRedirects(false)
        .callTimeout(18, TimeUnit.SECONDS).build()
    fun default(root: String): String = fixtureCatalog(root) ?: BuildConfig.DALAPP_CATALOG

    fun validate(text: String, root: String): HttpUrl? {
        val url = text.toHttpUrlOrNull() ?: return null
        if (!url.isHttps && text != fixtureCatalog(root)) return null
        return url.takeIf { it.query == null && it.fragment == null && it.username.isEmpty() && it.password.isEmpty() &&
            it.pathSegments.last() == "catalog.json" && text.none { c -> c.isWhitespace() || c == '\\' || c == '@' } }
    }

    private class MissingCatalog : IOException()
    private suspend fun get(url: HttpUrl, limit: Long) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).build()
        com.henry.dalapp.network.NetworkRoute.newCall(client, request).execute().use { response ->
            if (response.code == 404) throw MissingCatalog()
            if (!response.isSuccessful) throw IOException()
            val source = response.body.source()
            if (source.request(limit + 1)) throw IOException()
            source.readByteArray()
        }
    }
    suspend fun read(url: HttpUrl) = withContext(Dispatchers.Default) {
        // Keep the authorized URL and archive base unchanged. A legacy mirror
        // without the sibling feed may return 404. Never downgrade on bad data.
        val bytes = try {
            get(requireNotNull(url.resolve("catalog-v2.json")), 256 * 1024)
        } catch (_: MissingCatalog) {
            get(url, 256 * 1024)
        }
        AddonCatalog.parse(bytes.decodeToString())
    }
    suspend fun verify(url: HttpUrl, addon: Addon): String {
        val file = requireNotNull(url.resolve(addon.file))
        val bytes = get(file, 8 * 1024 * 1024)
        val sha = withContext(Dispatchers.Default) {
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
        if (sha != addon.sha256) throw AddonFailure(R.string.addon_checksum)
        return file.toString()
    }
}

internal fun Addon.isNewerThan(current: String?): Boolean {
    if (current == null) return false
    fun parts(s: String) = s.substringBefore('-').split('.').mapNotNull { it.toIntOrNull() }
    val next = parts(version)
    val old = parts(current)
    if (next.size != 3 || old.size != 3) return false
    for (i in next.indices) if (next[i] != old[i]) return next[i] > old[i]
    if ('-' !in current) return false
    if ('-' !in version) return true
    val a = version.substringAfter('-').split('.')
    val b = current.substringAfter('-').split('.')
    for (i in 0 until minOf(a.size, b.size)) {
        if (a[i] == b[i]) continue
        val x = a[i].toIntOrNull()
        val y = b[i].toIntOrNull()
        return when { x == null && y == null -> a[i] > b[i]; x == null -> true; y == null -> false; else -> x > y }
    }
    return a.size > b.size
}
