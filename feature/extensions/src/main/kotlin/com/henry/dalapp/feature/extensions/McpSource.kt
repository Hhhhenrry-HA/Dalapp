package com.henry.dalapp.feature.extensions

import com.henry.dalapp.agent.McpEndpoint
import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.env.McpNpm
import kotlinx.serialization.json.*

/** Parsing is offline. Only the explicitly selected entry may replace an editor draft. */
internal sealed interface McpSource {
    class Http(val url: String, val headers: Map<String, String>) : McpSource
    class Npm(val coordinate: String, val arguments: List<String>, val previous: com.henry.dalapp.session.McpInstallation? = null) : McpSource
    enum class Other(val help: String) : McpSource {
        WEBSITE("这是项目或软件包网页，不是服务地址。请在项目说明中找到 Streamable HTTP 地址、MCP 配置或 npm 包名。"),
        STDIO("这是 stdio 启动配置，需要在设备上运行。这里只能安装公开 npm 包。请核对项目提供的运行环境、参数和启动方式。"),
        ENVIRONMENT("这份配置需要环境变量或路径等额外设置，不能只安装包。请在设备上按项目说明配置，或使用服务提供的远程地址。"),
        SSE("这是旧式 SSE 连接。请向服务方索取 Streamable HTTP 地址；支持用 SSE 返回结果。"),
        COMMAND("这是命令，不是服务地址。请提供独立的 npm 包名或完整的 MCP JSON 配置，不能直接运行终端命令。"),
        INVALID("请检查地址、配置格式和必填项。使用完整的 HTTP(S) 地址，不含用户名、密码或片段。"),
        HEADERS("请检查请求头。不要包含重复名称、传输控制字段或待替换的变量。"),
        MIXED("一项配置只能指定远程地址或本机命令，不能混用启动参数和请求头。"),
    }
}

internal class McpChoice(val name: String?, val source: McpSource)

internal fun McpServerConfig.replaceSource(choice: McpChoice): McpServerConfig {
    val target = choice.source as McpSource.Http
    return copy(name = choice.name ?: name, url = target.url, headers = target.headers.toMap(), enabled = false)
}

internal fun parseMcpInput(raw: String): List<McpChoice> {
    fun single(source: McpSource) = listOf(McpChoice(null, source))
    val invalid = single(McpSource.Other.INVALID)
    if (raw.length > 65_536) return invalid
    val text = raw.trim()
    if (text.isEmpty()) return invalid
    if (text.startsWith('{')) {
        return try {
            val root = Json.parseToJsonElement(text).jsonObject
            val wrappers = listOf("mcpServers", "servers").filter { it in root }
            if (wrappers.isEmpty()) return listOf(McpChoice(root["name"]?.literal(), parseConfig(root)))
            if (wrappers.size != 1 || root.keys.any { it in urlFields || it in stdioFields || it == "headers" }) return invalid
            val servers = root.getValue(wrappers.single()).jsonObject
            if (servers.size !in 1..32) return invalid
            servers.map { (key, value) ->
                val name = key.takeIf(McpEndpoint::validName)
                McpChoice(name, if (name != null && value is JsonObject) parseConfig(value) else McpSource.Other.INVALID)
            }
        } catch (_: IllegalArgumentException) { invalid }
    }
    if (McpEndpoint.website(text) != null || text.startsWith("github.com/", true) ||
        text.startsWith("git@github.com:", true) || text.endsWith(".git", true)) return single(McpSource.Other.WEBSITE)
    if (McpEndpoint.host(text) != null) return single(McpSource.Http(text, emptyMap()))
    if (text.contains("://") && !text.contains(' ')) return invalid
    val words = text.split(Regex("\\s+"))
    if (words.first() == "npx" && text.none(Char::isISOControl) && words.all { it.matches(Regex("[a-zA-Z0-9_@/.:=-]+")) }) {
        return single(npx(words.drop(1)))
    }
    if (words.size > 1 || words.first() in setOf("sh", "bash", "node", "npm", "python", "python3", "uv", "uvx", "npx", "docker", "pnpm", "bunx")) {
        return single(McpSource.Other.COMMAND)
    }
    return if (McpNpm.coordinate(text) != null) single(McpSource.Npm(text, emptyList())) else invalid
}

private val urlFields = setOf("url", "httpUrl", "serverUrl")
private val stdioFields = setOf("command", "args", "env", "cwd", "envFile")
private fun JsonElement.literal() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun parseConfig(entry: JsonObject): McpSource {
    val type = entry["type"]?.literal()?.lowercase() ?: if ("type" in entry) return McpSource.Other.INVALID else ""
    val urls = entry.keys.intersect(urlFields)
    val hasLocal = entry.keys.any { it in stdioFields } || type == "stdio"
    if (hasLocal) {
        if (urls.isNotEmpty() || "headers" in entry || type !in setOf("", "stdio")) return McpSource.Other.MIXED
        if (entry.keys.any { it !in setOf("name", "type", "command", "args", "env") } ||
            ("env" in entry && entry["env"] != buildJsonObject {})) return McpSource.Other.ENVIRONMENT
        val command = entry["command"]?.literal() ?: return McpSource.Other.INVALID
        if (command != "npx") return McpSource.Other.STDIO
        val args = entry["args"] as? JsonArray ?: return McpSource.Other.STDIO
        return npx(args.map { it.literal() ?: return McpSource.Other.INVALID })
    }
    if (type == "sse") return McpSource.Other.SSE
    if (urls.size != 1 || type !in setOf("", "http", "streamable-http", "streamablehttp", "streamable_http", "remote")) return McpSource.Other.INVALID
    if (entry.keys.any { it !in urlFields && it !in setOf("type", "name", "headers", "disabled", "enabled", "timeout", "description") }) return McpSource.Other.INVALID
    val url = entry[urls.single()]?.literal()?.trim() ?: return McpSource.Other.INVALID
    if (McpEndpoint.website(url) != null) return McpSource.Other.WEBSITE
    if (McpEndpoint.host(url) == null) return McpSource.Other.INVALID
    val obj = entry["headers"] ?: buildJsonObject {}
    if (obj !is JsonObject) return McpSource.Other.HEADERS
    val headers = obj.mapValues { it.value.literal() ?: return McpSource.Other.HEADERS }
    return if (McpEndpoint.headers(headers)) McpSource.Http(url, headers)
        else McpSource.Other.HEADERS
}

private fun npx(values: List<String>): McpSource {
    val arguments = if (values.firstOrNull() in setOf("-y", "--yes")) values.drop(1) else values
    val spec = arguments.firstOrNull() ?: return McpSource.Other.STDIO
    if (McpNpm.coordinate(spec) == null) return McpSource.Other.STDIO
    val args = arguments.drop(1)
    return if (McpNpm.validArgs(args)) McpSource.Npm(spec, args) else McpSource.Other.ENVIRONMENT
}
