package com.henry.dalapp.agent

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The same admission check applies to pasted input, saved services and a restored configuration. */
object McpEndpoint {
    private val websites = setOf(
        "github.com", "www.github.com", "api.github.com", "gist.github.com", "raw.githubusercontent.com", "codeload.github.com",
        "npmjs.com", "www.npmjs.com", "registry.npmjs.org", "pypi.org", "gitlab.com", "bitbucket.org",
    )
    private val reserved = setOf(
        "host", "accept", "content-length", "content-type", "transfer-encoding", "connection", "upgrade",
        "te", "trailer", "proxy-authorization", "proxy-authenticate", "proxy-connection", "mcp-session-id",
        "mcp-protocol-version", "accept-encoding", "keep-alive", "expect",
    )
    private val token = Regex("""[!#$%&'*+.^_`|~0-9A-Za-z-]+""")

    fun website(input: String): String? = input.toHttpUrlOrNull()?.host?.trimEnd('.')?.takeIf { it in websites }

    fun host(input: String): String? {
        if (input.length !in 1..8192 || input.any { it.isWhitespace() || it.isISOControl() || it == '\\' } ||
            input.substringBefore("://").lowercase() !in setOf("https", "http") ||
            input.substringAfter("://", "").substringBefore('/').substringBefore('?').let { it.isBlank() || '@' in it } ||
            input.contains("${'$'}{") || input.contains("{{")) return null
        val parsed = input.toHttpUrlOrNull() ?: return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.fragment != null ||
            parsed.host.trimEnd('.') in websites || parsed.encodedPath.endsWith(".git", true)) return null
        return parsed.host
    }

    fun validName(name: String) = name.isNotBlank() && name.length <= 128 && name.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }

    fun header(name: String, value: String) = name.length <= 128 && token.matches(name) && name.lowercase() !in reserved &&
        value.length <= 8192 && value.all { it in ' '..'~' || it == '\t' } && !value.contains("${'$'}{") && !value.contains("{{")

    fun headers(values: Map<String, String>) = values.size <= 32 &&
        values.keys.map { it.lowercase() }.distinct().size == values.size && values.all { (key, value) -> header(key, value) }

    fun valid(config: McpServerConfig) = validName(config.name) && host(config.url) != null && headers(config.headers)
}
