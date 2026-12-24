package com.henry.dalapp.network

import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Only editable connection fields, never the generated CLI settings or local handshake memory. */
internal enum class NodeField(val key: String, val group: String? = null, val secret: Boolean = false) {
    SERVER("server"), PORT("port"), USERNAME("username"), PASSWORD("password", secret = true),
    UUID("uuid", secret = true), TOKEN("token", secret = true), CIPHER("cipher"),
    SNI("sni"), SERVER_NAME("servername"), FLOW("flow"), FINGERPRINT("client-fingerprint"),
    PUBLIC_KEY("public-key", "reality-opts"), SHORT_ID("short-id", "reality-opts", secret = true),
    WS_PATH("path", "ws-opts", secret = true), GRPC_SERVICE("grpc-service-name", "grpc-opts"),
    OBFS_PASSWORD("obfs-password", secret = true);

    private fun entry(config: JsonObject) = if (group == null) config[key] else (config[group] as? JsonObject)?.get(key)

    fun value(config: JsonObject) = (entry(config) as? JsonPrimitive)?.contentOrNull.orEmpty()

    fun applies(config: JsonObject): Boolean {
        val type = (config["type"] as? JsonPrimitive)?.content
        if (this == SNI && type == "vmess") return false // Mihomo VMess reads servername, not sni.
        val existing = entry(config)
        if (existing != null) return existing is JsonPrimitive
        return when (this) {
            USERNAME, PASSWORD -> type == "http" || type == "socks5"
            SERVER_NAME -> when (type) {
                "vless" -> "sni" !in config
                "vmess" -> (config["tls"] as? JsonPrimitive)?.content.equals("true", ignoreCase = true) || "sni" in config
                else -> false
            }
            SNI -> type != "vless" && "servername" !in config &&
                (config["tls"] == JsonPrimitive(true) || type in setOf("trojan", "tuic", "hysteria2"))
            WS_PATH -> config["network"] == JsonPrimitive("ws") &&
                ("ws-opts" !in config || config["ws-opts"] is JsonObject)
            SHORT_ID, PUBLIC_KEY, FINGERPRINT -> config["reality-opts"] is JsonObject
            else -> false
        }
    }
}

/** Preserve exact scalar types, nesting and ordering for every untouched field. In particular,
 * renaming a node with a quoted YAML port must not change its identity. */
internal fun NetworkNode.edited(
    targetSource: String, name: String, values: Map<NodeField, String>, link: String? = null,
): NetworkNode {
    require(name.isNotBlank() && name.length <= 256)
    val updated = if (link == null) editFields(targetSource, values) else {
        // A replacement is one local node, never a request to fetch a subscription.
        require(subscriptionUrl(link.trim()) == null)
        val imported = parseNodes(targetSource, link)
        require(imported.skipped == 0)
        imported.nodes.single().also { it.config.validateEditedProtocol(NodeField.entries.toSet()) }
    }
    val defaultName = defaultNodeName(NodeField.SERVER.value(config), NodeField.PORT.value(config).toInt())
    return if (name == this.name && name == defaultName) updated else updated.copy(name = name)
}

private fun NetworkNode.editFields(targetSource: String, values: Map<NodeField, String>): NetworkNode {
    val config = this.config.toMutableMap()
    val changed = mutableSetOf<NodeField>()
    for ((field, raw) in values) {
        require(field.applies(this.config))
        val original = field.value(this.config)
        if (raw == original) continue
        val value = if (field == NodeField.PASSWORD || field == NodeField.OBFS_PASSWORD) raw else raw.trim()
        if (value == original) continue
        val updated = when (field) {
            NodeField.PORT -> JsonPrimitive(requireNotNull(value.toIntOrNull()).also { require(it in 1..65535) })
            NodeField.SERVER -> {
                val host = value.removeSurrounding("[", "]")
                if (':' in host) require(java.net.URI("http://[$host]/").host != null)
                JsonPrimitive(host)
            }
            NodeField.PUBLIC_KEY -> JsonPrimitive(value.also { require(it.isNotEmpty()) })
            NodeField.SHORT_ID -> JsonPrimitive(value)
            else -> value.takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it) }
        }
        val group = field.group
        val fields = if (group == null) config else (config[group] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
        if (updated == null) fields.remove(field.key) else fields[field.key] = updated
        if (group != null) config[group] = JsonObject(fields)
        changed += field
    }
    if (changed.isEmpty() && targetSource == sourceId) return this
    return importNode(targetSource, JsonObject(config).also { it.validateEditedProtocol(changed) })
}

// Mihomo v1.19.27 delegates SS names to sing-shadowsocks2 v0.2.7 (exact, case-sensitive registry).
private val ssCiphers = setOf(
    "none", "aes-128-ctr", "aes-192-ctr", "aes-256-ctr", "aes-128-cfb", "aes-192-cfb", "aes-256-cfb",
    "rc4-md5", "chacha20-ietf", "xchacha20", "chacha20",
    "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
    "chacha8-ietf-poly1305", "xchacha8-ietf-poly1305", "rabbit128-poly1305", "aes-128-ccm", "aes-192-ccm", "aes-256-ccm",
    "aes-128-gcm-siv", "aes-256-gcm-siv", "aegis-128l", "aegis-256", "aez-384", "deoxys-ii-256-128",
    "lea-128-gcm", "lea-192-gcm", "lea-256-gcm", "ascon128", "ascon128a",
)
private val ss2022KeySizes = mapOf(
    "2022-blake3-aes-128-gcm" to 16, "2022-blake3-aes-256-gcm" to 32,
    "2022-blake3-chacha20-poly1305" to 32, "2022-blake3-chacha8-poly1305" to 32,
    "2022-blake3-aes-128-ccm" to 16, "2022-blake3-aes-256-ccm" to 32,
)
private val realityKey = Regex("[A-Za-z0-9_-]{43}")
private val realityShortId = Regex("(?:[0-9a-fA-F]{2}){0,8}")

/** Validate edited fields, or all of the fields for a replacement; don't retroactively reject saved nodes. */
private fun JsonObject.validateEditedProtocol(changed: Set<NodeField>) {
    if (changed.isEmpty()) return
    val type = (get("type") as? JsonPrimitive)?.content
    if (type == "ss") {
        val cipher = NodeField.CIPHER.value(this)
        val size = ss2022KeySizes[cipher]
        if (NodeField.CIPHER in changed) require(cipher in ssCiphers || size != null)
        if (size != null && (NodeField.CIPHER in changed || NodeField.PASSWORD in changed)) {
            val keys = NodeField.PASSWORD.value(this).split(':')
            if ("-chacha" in cipher) require(keys.size == 1) // These methods don't use multiple identity keys.
            for (key in keys) {
                // Go's standard decoder ignores CR/LF but requires padding where applicable.
                val encoded = key.filterNot { it == '\r' || it == '\n' }
                require(encoded.length % 4 == 0 && Base64.getDecoder().decode(encoded).size == size)
            }
        }
    }
    if (type !in setOf("vmess", "vless", "trojan")) return
    val rawReality = get("reality-opts") ?: return
    if (NodeField.PUBLIC_KEY !in changed && NodeField.SHORT_ID !in changed) return
    val options = requireNotNull(rawReality as? JsonObject)
    if (NodeField.PUBLIC_KEY in changed) {
        options["public-key"]?.let { raw ->
            val key = requireNotNull((raw as? JsonPrimitive)?.contentOrNull)
            // Mihomo's RawURLEncoding accepts line breaks but not '=' padding. An empty YAML key disables REALITY.
            if (key.isNotEmpty()) {
                val encoded = key.filterNot { it == '\r' || it == '\n' }
                require(realityKey.matches(encoded) && Base64.getUrlDecoder().decode(encoded).size == 32)
            }
        }
    }
    if (NodeField.SHORT_ID in changed) {
        options["short-id"]?.let { raw ->
            require(realityShortId.matches(requireNotNull((raw as? JsonPrimitive)?.contentOrNull)))
        }
    }
}

/** Subscription entries remain provider-owned; their edited copies are independent manual nodes. */
internal fun NetworkState.editNode(original: NetworkNode, updated: NetworkNode): NetworkState {
    val source = sources.single { it.id == original.sourceId }
    val live = nodes.single { it.id == original.id }
    require(live.name == original.name && updated.name.isNotBlank())
    if (source.subscription) {
        require(sources.none { it.id == updated.sourceId })
        return copy(sources = sources + NetworkSource(updated.sourceId, updated.name, null), nodes = nodes + updated.copy(realityPq = null))
    }
    require(updated.sourceId == source.id)
    require(updated.id == live.id || nodes.none { it.id == updated.id })
    val replacement = if (updated.id == live.id) live.copy(name = updated.name) else updated.copy(realityPq = null)
    val single = nodes.count { it.sourceId == source.id } == 1
    return copy(
        nodes = nodes.map { if (it.id == live.id) replacement else it },
        sources = if (single) sources.map { if (it.id == source.id) it.copy(name = replacement.name) else it } else sources,
        selectedId = if (selectedId == live.id) replacement.id else selectedId,
    )
}

internal fun NetworkState.editSource(original: NetworkSource, updated: NetworkSource, imported: NodeImportResult?): NetworkState {
    require(original in sources && original.id == updated.id && original.subscription == updated.subscription)
    require(updated.name.isNotBlank() && (original.url == updated.url || imported != null))
    val next = if (imported == null) this else replace(original.id, imported.nodes)
    return next.copy(sources = sources.map { if (it.id == original.id) updated else it }, skippedNodes = imported?.skipped ?: 0)
}
