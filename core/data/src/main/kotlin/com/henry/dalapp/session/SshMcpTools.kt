package com.henry.dalapp.session

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.McpDeviceFailure
import com.henry.dalapp.env.SshHostChanged
import kotlinx.serialization.json.*

internal fun sshCatalog(item: McpInstallation, list: JsonArray): List<SshTool> {
    require(list.size in 1..64)
    return mcpDescriptors(item.id, item.pkg, list, MCP_SSH_PREFIX).mapIndexed { index, descriptor ->
        val raw = list[index].jsonObject
        require(raw["inputSchema"] is JsonObject && descriptor.remoteName.matches(Regex("[a-zA-Z0-9_.-]{1,128}")))
        SshTool(descriptor, raw["description"]?.jsonPrimitive?.contentOrNull.orEmpty())
    }
}

/** The preview is private to the Android approval dialog. Network I/O begins only after approval. */
internal fun sshMcpTool(item: McpInstallation, tool: SshTool, invoke: suspend (JsonObject) -> ToolExecutionResult): AgentTool = object : AgentTool {
    override val definition = tool.descriptor.definition()
    override fun requiresApproval(mode: ApprovalMode, arguments: JsonObject?) = true
    override suspend fun prepare(arguments: JsonObject): PreparedTool {
        val used = java.util.concurrent.atomic.AtomicBoolean()
        val preview = buildJsonObject {
            put("summary", "${item.target.name} · ${item.target.address}\n${item.coordinate} · ${item.entry}\n" +
                "将以此 SSH 账号的权限启动第三方程序并调用 ${tool.descriptor.remoteName}。程序可以读写该账号的文件并联网。")
        }
        return PreparedTool(preview, requiresExplicitApproval = true) {
            if (used.compareAndSet(false, true)) invoke(arguments) else mcpDenied()
        }
    }
    override suspend fun execute(arguments: JsonObject) = mcpDenied()
}

internal fun mcpDenied() = ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"ok":false}""")
internal fun mcpUnknown() = ToolExecutionResult(ToolOutcomeStatus.UNCONFIRMED, """{"ok":false,"status":"unconfirmed"}""")

internal fun mcpDeviceMessage(error: Exception) = when ((error as? McpDeviceFailure)?.code) {
    "target" -> "设备已移除或登录信息已变化。请核对原设备和指纹。"
    "python" -> "需要 Python 3.8 以上。请在目标设备安装 python3，确认 SSH 登录后可使用。"
    "node", "npm" -> "请在目标设备安装 Linux 对应架构的 Node.js 长期支持版（至少 18）及 npm 8 以上，确保在 /usr/local/bin 或 /usr/bin 可用，再检查。"
    "linux" -> "这项安装仅支持 Linux 设备。"
    "busy" -> "该设备的安装目录仍在使用。请等当前操作结束后再试。"
    "folder" -> "账号主目录不可写、安装目录无效或归属与记录不符，请在设备上核对。"
    "bin" -> "这个包没有可确认的命令入口，请核对项目安装说明。"
    "input" -> "包名、精确版本号或参数格式不受支持，或输入过长。"
    "network" -> "设备无法通过 HTTPS 访问 registry.npmjs.org。请核对设备的 DNS、联网和系统证书。"
    "registry" -> "npm 仓库未返回可核对的软件包资料。"
    "notFound" -> "未找到公开软件包或指定版本，请核对包名和版本号。"
    "changed" -> "包或工具定义与确认时不符。请停用并重新核对来源。"
    "npmInstall" -> "安装未通过。请检查 Node.js 版本、架构、可用空间和依赖网络；不支持必须执行安装脚本的包。"
    "protocol", "tools" -> "请检查启动参数和 stdio 协议。仅支持单页 1 至 64 个工具的服务。"
    "stopped" -> "已中止本次会话，已发生的操作不会撤销。"
    "revoked" -> "权限已撤销。"
    "storage" -> "未保存安装结果，请检查手机存储空间。"
    else -> if (error is SshHostChanged) "服务器指纹不符，已拒绝连接。" else "操作未确认。请核对 SSH 登录、局域网权限、设备上的程序和实际结果，不要直接重试。"
}
