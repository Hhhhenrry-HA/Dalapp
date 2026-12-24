package com.henry.dalapp.network

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.*
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

internal const val MAX_NETWORK_INPUT_CHARS = 1_048_576
private const val MAX_NODES = 256
private const val MAX_LINE = 65_536
private val protocols = setOf("ss", "vmess", "vless", "trojan", "hysteria2", "tuic", "socks5", "http")
private val fields = setOf(
    "name", "type", "server", "port", "uuid", "password", "username", "cipher", "alterId", "udp", "tls",
    "skip-cert-verify", "servername", "sni", "network", "flow", "client-fingerprint", "ip-version", "fingerprint",
    "alpn", "tfo", "congestion-controller", "ws-opts", "grpc-opts", "reality-opts", "packet-encoding",
    "udp-relay-mode", "disable-sni", "reduce-rtt", "obfs", "obfs-password", "up", "down", "ports", "hop-interval",
    "plugin", "plugin-opts", "smux", "http-opts", "h2-opts", "xudp", "packet-addr", "encryption", "global-padding",
    "authenticated-length", "token", "headers", "udp-over-tcp", "udp-over-tcp-version", "dialer-ip-version",
)

internal data class NodeImportResult(val nodes: List<NetworkNode>, val skipped: Int)

internal fun parseNodes(sourceId: String, input: String): NodeImportResult {
    require(input.length <= MAX_NETWORK_INPUT_CHARS)
    val text = input.trim().removePrefix("\uFEFF")
    val decoded = if (':' in text) text else decode64(text.filterNot(Char::isWhitespace))
    val yaml = Regex("(?m)^\\s*proxies\\s*:").containsMatchIn(decoded) || decoded.startsWith('{')
    val entries = if (yaml) yamlEntries(decoded) else decoded.lineSequence()
        .map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') }
        .take(MAX_NODES + 1).toList()
    require(entries.size in 1..MAX_NODES)

    val nodes = entries.mapNotNull { entry ->
        val node = try {
            importNode(sourceId, if (yaml) yamlNode(entry) else parseShare(entry as String))
        } catch (_: IllegalArgumentException) {
            null // Invalid fields, JSON, Base64, or unsupported protocol/transport.
        } catch (_: URISyntaxException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
        node
    }
    // Do not return an empty replacement: callers must leave existing settings untouched.
    require(nodes.isNotEmpty())
    return NodeImportResult(nodes, entries.size - nodes.size)
}

internal fun defaultNodeName(server: String, port: Int) = "$server:$port".take(256)

internal fun importNode(sourceId: String, config: JsonObject): NetworkNode {
    val type = requireNotNull(config["type"]?.jsonPrimitive?.content)
    require(type in protocols)
    fun present(field: String) = !config[field]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
    when (type) {
        "ss" -> require(present("cipher") && present("password"))
        "vless", "vmess" -> require(present("uuid"))
        "trojan", "hysteria2" -> require(present("password"))
        "tuic" -> require(present("token") || (present("uuid") && present("password")))
    }
    val server = requireNotNull(config["server"]?.jsonPrimitive?.content)
    require(server.isNotBlank() && server.none { it.isWhitespace() || it in "/@?#" })
    val port = requireNotNull(config["port"]?.jsonPrimitive?.intOrNull)
    require(port in 1..65535)
    val name = config["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: defaultNodeName(server, port)
    require(config.toString().length <= MAX_LINE)
    val outbound = JsonObject((config - "name").toSortedMap())
    val digest = MessageDigest.getInstance("SHA-256").digest(outbound.toString().toByteArray())
    val id = sourceId + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    return NetworkNode(id, name.take(256), sourceId, outbound)
}

/** Nothing above proxies (rules, scripts, providers, listeners etc.) enters the core configuration. */
private fun yamlEntries(input: String): List<*> {
    val options = LoaderOptions().apply {
        codePointLimit = MAX_NETWORK_INPUT_CHARS
        maxAliasesForCollections = 0
        nestingDepthLimit = 16
        isAllowDuplicateKeys = false
    }
    val root = Yaml(SafeConstructor(options)).load<Any>(input) as? Map<*, *>
    return requireNotNull(root?.get("proxies") as? List<*>)
}

private fun yamlNode(entry: Any?): JsonObject {
    val node = requireNotNull(entry as? Map<*, *>)
    require(node.keys.all { it is String && it in fields })
    return yamlJson(node, 0).jsonObject
}

private fun yamlJson(value: Any?, depth: Int): JsonElement {
    require(depth <= 5)
    return when (value) {
        is Map<*, *> -> JsonObject(value.entries.associate { (key, item) ->
            require(key is String && key.lowercase() !in setOf("private-key", "certificate", "dialer-proxy", "path-file"))
            key to yamlJson(item, depth + 1)
        }.toSortedMap())
        is List<*> -> JsonArray(value.map { yamlJson(it, depth + 1) })
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        else -> throw IllegalArgumentException()
    }
}

private fun parseShare(text: String): JsonObject {
    require(text.length <= MAX_LINE)
    val scheme = text.substringBefore("://").lowercase()
    val type = when (scheme) {
        "socks" -> "socks5"
        "https" -> "http"
        "hy2" -> "hysteria2"
        else -> scheme
    }
    require(type in protocols)
    val body = text.substringAfter("://").substringBefore('#')
    val label = decode(text.substringAfter('#', ""))
    if (type == "vmess") return vmess(decode64(body), label)
    val legacy = type == "ss" && '@' !in body.substringBefore('?')
    val decodedAuthority = if (legacy) decode64(body.substringBefore('?')) else body
    val authority = if (legacy) {
        val query = body.substringAfter('?', "")
        decodedAuthority.substringAfterLast('@') + if (query.isEmpty()) "" else "?$query"
    } else body
    val uri = URI("$scheme://$authority")
    val params = uri.rawQuery.orEmpty().split('&').filter { it.contains('=') }.associate {
        decode(it.substringBefore('=')) to decode(it.substringAfter('='))
    }
    val raw = uri.rawUserInfo.orEmpty()
    val account = decode(raw.substringBefore(':'))
    val password = decode(raw.substringAfter(':', ""))
    return buildJsonObject {
        put("type", type)
        put("server", requireNotNull(uri.host).removeSurrounding("[", "]"))
        put("port", uri.port)
        if (label.isNotBlank()) put("name", label)
        params["sni"]?.let { put(if (type == "vless") "servername" else "sni", it) }
        params["alpn"]?.let { put("alpn", JsonArray(it.split(',').map { part -> JsonPrimitive(part) })) }
        if (params["insecure"] == "1" || params["allowInsecure"] == "1") put("skip-cert-verify", true)
        when (type) {
            "vless", "trojan" -> {
                require(account.isNotEmpty())
                put(if (type == "vless") "uuid" else "password", account)
                params["flow"]?.let { put("flow", it) }
                params["fp"]?.let { put("client-fingerprint", it) }
                if (type == "vless") put("tls", params["security"] in setOf("tls", "reality"))
                if (params["security"] == "reality") {
                    putJsonObject("reality-opts") {
                        put("public-key", requireNotNull(params["pbk"]?.takeIf { it.isNotBlank() }))
                        put("short-id", params["sid"].orEmpty())
                    }
                    if (params["fp"] == null) put("client-fingerprint", "chrome")
                }
                transport(params["type"], params["host"], params["path"], params["serviceName"])
            }
            "ss" -> {
                require(params["plugin"] == null)
                val pair = when {
                    legacy -> decodedAuthority.substringBeforeLast('@')
                    ':' in raw -> "$account:$password"
                    else -> decode64(raw)
                }
                require(':' in pair)
                put("cipher", pair.substringBefore(':'))
                put("password", pair.substringAfter(':'))
            }
            "hysteria2" -> {
                put("password", decode(raw))
                params["obfs"]?.let { put("obfs", it) }
                params["obfs-password"]?.let { put("obfs-password", it) }
            }
            "tuic" -> {
                put("uuid", account)
                put("password", password)
                params["congestion_control"]?.let { put("congestion-controller", it) }
                params["udp_relay_mode"]?.let { put("udp-relay-mode", it) }
            }
            "socks5", "http" -> {
                require(uri.path.orEmpty() in listOf("", "/"))
                if (account.isNotBlank()) put("username", account)
                if (password.isNotEmpty()) put("password", password)
                if (scheme == "https" || params["tls"] == "true") put("tls", true)
            }
        }
    }
}

private fun vmess(data: String, label: String): JsonObject {
    val source = Json.parseToJsonElement(data).jsonObject
    fun field(key: String) = source[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
    return buildJsonObject {
        put("type", "vmess")
        put("name", label.ifBlank { field("ps").orEmpty() })
        put("server", requireNotNull(field("add")))
        put("port", requireNotNull(field("port")).toInt())
        put("uuid", requireNotNull(field("id")))
        put("alterId", field("aid")?.toInt() ?: 0)
        put("cipher", field("scy") ?: "auto")
        put("tls", field("tls") in setOf("tls", "true"))
        field("sni")?.let { put("servername", it) }
        field("fp")?.let { put("client-fingerprint", it) }
        transport(field("net"), field("host"), field("path"), field("path"))
    }
}

private fun JsonObjectBuilder.transport(network: String?, host: String?, path: String?, service: String?) {
    if (network == null || network == "tcp") return
    put("network", network)
    when (network) {
        "ws" -> putJsonObject("ws-opts") {
            path?.let { put("path", it) }
            host?.let { putJsonObject("headers") { put("Host", it) } }
        }
        "grpc" -> putJsonObject("grpc-opts") { put("grpc-service-name", service.orEmpty()) }
        else -> throw IllegalArgumentException()
    }
}

private fun decode(value: String) = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
private fun decode64(value: String): String = Base64.getDecoder()
    .decode(decode(value).replace('-', '+').replace('_', '/')).decodeToString(throwOnInvalidSequence = true)
