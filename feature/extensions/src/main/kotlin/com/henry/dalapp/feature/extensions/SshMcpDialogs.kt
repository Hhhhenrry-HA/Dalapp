package com.henry.dalapp.feature.extensions

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.env.McpNpm
import com.henry.dalapp.session.*
import com.henry.dalapp.ui.components.DalappDialogBody
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Composable
private fun Choice(label: String, checked: Boolean, enabled: Boolean = true, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected = checked, enabled = enabled, role = Role.RadioButton, onClick = choose).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        RadioButton(checked, onClick = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun SshMcpInstallDialog(manager: SshMcpManager, source: McpSource.Npm, onClose: (Boolean) -> Unit) {
    val devices by manager.devices.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val previous = source.previous
    val candidates = if (previous == null) devices else devices.filter { it.sameTarget(previous.target) }
    var selected by remember { mutableStateOf(previous?.target) }
    var confirmVersion by remember { mutableStateOf(false) }
    var targetPlan by remember { mutableStateOf<McpInstallPlan?>(null) }
    var entry by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var rawArgs by remember { mutableStateOf(Json.encodeToString(source.arguments)) }
    val args = remember(rawArgs) {
        runCatching { Json.decodeFromString<List<String>>(rawArgs) }.getOrNull()?.takeIf(McpNpm::validArgs)
    }
    val target = candidates.singleOrNull { it.sameTarget(selected) }
    val plan = targetPlan
    val bin = entry
    val sameVersion = previous != null && previous.version == plan?.version
    fun reset() { targetPlan = null; entry = null; error = null; confirmVersion = false }
    AlertDialog(
        onDismissRequest = { onClose(false) },
        title = { Text(when {
            previous != null -> "检查更新"
            plan == null -> "选择安装设备"
            else -> "确认安装"
        }) },
        text = {
            DalappDialogBody {
                Text(source.coordinate, style = MaterialTheme.typography.titleSmall)
                if (previous != null) Text("已安装 ${previous.version}。新版本将另装，不覆盖旧目录、不继承授权。")
                if (candidates.isEmpty()) Text("请先到设备管理中添加 SSH 设备并核验主机指纹。无需授予好友终端权限。")
                candidates.forEach { device ->
                    Choice("${device.name}\n${device.address}", device === target, !checking) { selected = device; reset() }
                }
                target?.let { Text(it.fingerprint, style = MaterialTheme.typography.labelSmall) }
                OutlinedTextField(
                    value = rawArgs, onValueChange = { rawArgs = it; reset() }, enabled = !checking,
                    modifier = Modifier.fillMaxWidth(), maxLines = 5,
                    label = { Text("启动参数（JSON 数组）") }, isError = args == null,
                    supportingText = { Text("无参数用 []。参数将对设备上的其他进程可见，请勿填入密钥。") },
                )
                if (plan == null) {
                    Text("检查会通过 SSH 在目标设备上核对 Linux、Python、Node.js 和 npm，并联网向 registry.npmjs.org 查询此包。不会安装或启动它。")
                    Text("只支持公开 npm 包。使用专用低权限账号，不要用 root。", color = MaterialTheme.colorScheme.error)
                } else if (sameVersion) {
                    Text("已安装的版本与 npm 上的 latest 相同，无需更新。")
                } else {
                    if (previous != null) Choice("另装 npm 的 latest 版本 ${plan.version}", confirmVersion) { confirmVersion = true }
                    Text("${plan.architecture} · Node.js ${plan.node} · npm ${plan.npm}")
                    if (plan.engine.isNotBlank()) Text("软件包要求的 Node.js 版本：${plan.engine}")
                    Text("${plan.pkg}@${plan.version} · 选择项目说明中的启动入口", style = MaterialTheme.typography.titleSmall)
                    plan.entries.forEach { name -> Choice(name, name == bin) { entry = name } }
                    Text("将在 ${plan.target.address} 的 ~/.dalapp-mcp 下新建独立目录，联网下载软件包及其依赖。不会运行安装脚本，也不修改系统环境。")
                    Text("安装不启动服务、不授予好友权限。后续启动时第三方程序拥有此 SSH 账号的文件与网络权限。", color = MaterialTheme.colorScheme.error)
                }
                if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (selected != null && target == null) Text("设备信息已变化，请重新选择。", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(enabled = target != null && !checking && args != null &&
                (plan == null || (!sameVersion && bin != null && (previous == null || confirmVersion))), onClick = {
                if (target == null || args == null) return@Button
                if (plan == null) {
                    checking = true
                    error = null
                    scope.launch {
                        try {
                            manager.inspect(target, source.coordinate, args)
                                .onSuccess { targetPlan = it }
                                .onFailure { error = it.message }
                        } finally { checking = false }
                    }
                } else if (bin != null) {
                    manager.install(plan, bin)
                    onClose(true)
                }
            }) { Text(if (plan == null) "检查设备与网络" else "确认联网安装") }
        },
        dismissButton = { TextButton(onClick = { onClose(false) }) { Text("取消") } },
    )
}

private enum class Manage { START, ACCESS, REMOVE, LOG }

@Composable
internal fun SshMcpCard(manager: SshMcpManager, service: McpDeviceService, onUpdate: () -> Unit) {
    val item = service.installation
    var detail by remember(item.id) { mutableStateOf<Manage?>(null) }
    val action = detail
    Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(item.coordinate, style = MaterialTheme.typography.titleMedium)
            Text("SSH · ${item.target.name} · ${item.target.address}", style = MaterialTheme.typography.bodySmall)
            Text(when {
                service.busy -> if (service.running) "正在运行" else "正在处理安装目录"
                !item.installed -> "安装未确认，可核对设备后卸载"
                service.enabled -> "已启用 · ${service.toolNames.size} 个工具 · ${service.allowed.size} 位手机好友获准使用"
                else -> "已安装 · 未启用"
            })
            if (service.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            service.log.lastOrNull()?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (service.enabled || service.running) {
                    TextButton(onClick = { manager.stop(service) }) { Text("停止并撤权") }
                    if (service.enabled) TextButton(onClick = { detail = Manage.ACCESS }) { Text("好友授权") }
                } else {
                    if (item.installed) TextButton(enabled = !service.busy, onClick = { detail = Manage.START }) { Text("测试启动") }
                    TextButton(enabled = !service.busy, onClick = { detail = Manage.REMOVE }) { Text("卸载") }
                }
                TextButton(onClick = { detail = Manage.LOG }) { Text("详情") }
            }
        }
    }
    if (action == null) return
    if (action == Manage.ACCESS && !service.enabled) {
        LaunchedEffect(Unit) { detail = null }
        return
    }
    var forgetOnly by remember(action) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { detail = null },
        title = { Text(when (action) {
            Manage.START -> "启动并读取工具？"
            Manage.ACCESS -> "好友授权"
            Manage.REMOVE -> if (forgetOnly) "只移除手机记录？" else "卸载设备上的服务？"
            Manage.LOG -> "服务详情"
        }) },
        text = {
            DalappDialogBody {
                Text("${item.target.name} · ${item.target.address}\n${item.coordinate} · ${item.entry}")
                Text(item.directory, style = MaterialTheme.typography.bodySmall)
                when (action) {
                    Manage.START -> {
                        Text("参数：${Json.encodeToString(item.args)}")
                        Text("第三方程序将以该 SSH 账号的权限运行，可以读写文件和联网。确认来源可信后再继续。", color = MaterialTheme.colorScheme.error)
                        Text("本次启动只读取工具清单，然后结束进程。授权后每次调用会重新启动。退出应用进程后需要重新启用和授权。")
                    }
                    Manage.ACCESS -> {
                        val roster by manager.assistants.collectAsStateWithLifecycle()
                        Text("授权的手机好友在私聊和群聊中都能使用，每次调用都需要你确认。停止服务即撤销全部授权，不影响终端授权。")
                        Text("可用工具：${service.toolNames.joinToString("、")}", style = MaterialTheme.typography.bodySmall)
                        if (roster.isEmpty()) Text("还没有可授权的手机好友。")
                        roster.forEach { assistant ->
                            val granted = assistant.id in service.allowed
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("${assistant.title} · ${assistant.id.takeLast(6)}", Modifier.weight(1f))
                                TextButton(enabled = granted || !service.busy, onClick = {
                                    if (granted) manager.revoke(service, assistant.id) else manager.grant(service, assistant.id)
                                }) { Text(if (granted) "撤销授权" else "授权使用") }
                            }
                        }
                    }
                    Manage.REMOVE -> if (forgetOnly) {
                        Text("不会连接设备或删除文件。之后需要自行处理上述目录。")
                    } else {
                        Text("将通过 SSH 删除上面整个安装目录，包括程序存放在其中的数据。不会删除账号或其他目录。")
                        TextButton(onClick = { forgetOnly = true }) { Text("已无法连接？只移除手机记录") }
                    }
                    Manage.LOG -> {
                        Text(item.target.fingerprint, style = MaterialTheme.typography.labelSmall)
                        Text("参数：${Json.encodeToString(item.args)}")
                        if (item.installed) {
                            TextButton(enabled = !service.busy, onClick = { detail = null; onUpdate() }) { Text("检查更新") }
                            Text("新版本会单独安装。确认可用后，可停用并卸载旧版本。")
                        }
                        Text("本次使用记录", style = MaterialTheme.typography.titleSmall)
                        if (service.log.isEmpty()) Text("暂无记录")
                        service.log.asReversed().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when (action) {
                    Manage.START -> manager.start(service)
                    Manage.REMOVE -> manager.remove(service, remote = !forgetOnly)
                    else -> Unit
                }
                detail = null
            }) { Text(when (action) {
                Manage.START -> "确认启动"
                Manage.REMOVE -> if (forgetOnly) "只移除记录" else "确认卸载"
                else -> "完成"
            }) }
        },
        dismissButton = { if (action == Manage.START || action == Manage.REMOVE) TextButton(onClick = { detail = null }) { Text("取消") } },
    )
}
