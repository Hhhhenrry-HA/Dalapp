package com.henry.dalapp.session

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.*
import com.henry.dalapp.storage.DalappRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.UUID

/** Phone-only SSH MCP. No input from HTTP configuration, HostWire, backup import or terminal grants. */
class SshMcpManager internal constructor(private val repo: DalappRepository, private val scope: CoroutineScope) {
    private val store = McpInstallStore(repo.mcpInstallations)
    private val persistence = Mutex()
    private val state = MutableStateFlow<List<McpDeviceService>>(emptyList())
    val services = state.asStateFlow()
    private val problem = MutableStateFlow<String?>(null)
    val storageProblem = problem.asStateFlow()
    private val loaded = CompletableDeferred<Unit>()
    val devices = repo.observeSshEnvironments().map { configs -> configs.filter { it.hostVerified }.map { McpDevice.of(it) } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    val assistants = repo.observeConversations().map { list -> list.filter { it.isAssistant && it.hostSshId == null } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        scope.launch {
            try {
                state.value = store.load().map { McpDeviceService(it) }
                loaded.complete(Unit)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                problem.value = "无法读取加密安装记录，已停止设备服务管理，不会覆盖原记录。"
                loaded.completeExceptionally(IllegalStateException())
            }
        }
        scope.launch {
            combine(devices, assistants, ::Pair).collect { (current, roster) ->
                state.update { list -> list.map { service ->
                    val target = service.installation.target
                    if (service.enabled && current.none { it.sameTarget(target) }) {
                        service.updated(catalog = emptyList(), grants = emptyMap(), event = "设备信息已变化，已停止并撤销授权。")
                    } else {
                        val kept = service.grants.filter { (id, grant) -> roster.any { it.id == id && it.createdAt == grant.createdAt } }
                        if (kept == service.grants) service else service.updated(grants = kept)
                    }
                } }
            }
        }
    }

    private suspend fun send(target: McpDevice, request: JsonObject, admit: suspend () -> Boolean = { true }): JsonObject {
        val config = repo.observeSshEnvironments().first().singleOrNull(target::matches) ?: throw McpDeviceFailure("target")
        return repo.useHostConnection(config) {
            currentCoroutineContext().ensureActive()
            if (!admit()) throw McpDeviceFailure("revoked")
            McpSshTransport.send(config, request)
        }
    }

    suspend fun inspect(device: McpDevice, coordinate: String, args: List<String>): Result<McpInstallPlan> {
        return try {
            loaded.await()
            val (pkg, revision) = McpNpm.coordinate(coordinate) ?: throw McpDeviceFailure("input")
            if (!McpNpm.validArgs(args)) throw McpDeviceFailure("input")
            val result = send(device, buildJsonObject {
                put("action", "inspect"); put("package", pkg); put("revision", revision)
            })
            fun field(key: String) = result.getValue(key).jsonPrimitive.content
            val version = field("version")
            val bins = result.getValue("entries").jsonArray.map { it.jsonPrimitive.content }
            require(McpNpm.validVersion(version) && (revision == "latest" || version == revision))
            require(bins.isNotEmpty() && bins.all(McpNpm.entry::matches))
            Result.success(McpInstallPlan(device, pkg, version, bins, args.toList(), field("node"), field("npm"),
                field("arch"), field("engine"), field("integrity")))
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { Result.failure(IllegalStateException(mcpDeviceMessage(error))) }
    }

    /** Commit before installing: an interrupted or failed install still has an exact, removable location. */
    private suspend fun persist(id: String, replacement: McpDeviceService?) = persistence.withLock {
        loaded.await()
        val next = state.value.filterNot { it.installation.id == id } + listOfNotNull(replacement)
        try { store.save(next.map { it.installation }) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            problem.value = "安装记录未能写入。请核对存储空间和设备上的实际文件。"
            throw McpDeviceFailure("storage")
        }
        state.update { current -> current.filterNot { it.installation.id == id } + listOfNotNull(replacement) }
        problem.value = null
    }

    fun install(plan: McpInstallPlan, entry: String) {
        require(entry in plan.entries)
        val item = McpInstallation(newId(), plan.target, plan.pkg, plan.version, entry, plan.args.toList(), installed = false)
        scope.launch {
            try {
                persist(item.id, McpDeviceService(item, busy = true, log = listOf("正在安装 ${item.coordinate}")))
                val result = send(item.target, item.request("install") { put("integrity", plan.integrity) })
                check(result["installed"] == JsonPrimitive(true))
                persist(item.id, McpDeviceService(item.confirmed(), log = listOf("已安装。测试启动后可单独授权。")))
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { finish(item, mcpDeviceMessage(error)) }
        }
    }

    private fun find(id: String) = state.value.singleOrNull { it.installation.id == id }

    private fun change(before: McpDeviceService, next: McpDeviceService): Boolean {
        while (true) {
            val all = state.value
            if (before !in all) return false
            if (state.compareAndSet(all, all.map { if (it === before) next else it })) return true
        }
    }

    private fun finish(item: McpInstallation, event: String) {
        state.update { list -> list.map { service ->
            if (service.installation !== item) service else service.updated(invocation = null, busy = false, event = event)
        } }
    }

    fun start(service: McpDeviceService) {
        val item = service.installation
        if (service.busy || service.enabled || !item.installed) return
        val active = McpInvocation(null, newId())
        val pending = service.updated(busy = true, invocation = active, event = "正在测试启动")
        if (!change(service, pending)) return
        scope.launch {
            try {
                val response = send(item.target, item.request("list") { put("run", active.run) }) { find(item.id) === pending }
                val catalog = sshCatalog(item, response.getValue("tools").jsonArray)
                if (!change(pending, pending.updated(catalog = catalog, busy = false, invocation = null,
                        event = "启动测试通过，发现 ${catalog.size} 个工具。每次调用单独启动。"))) {
                    finish(item, "已停止，测试结果已丢弃。")
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { finish(item, mcpDeviceMessage(error)) }
        }
    }

    fun grant(service: McpDeviceService, owner: String) {
        val assistant = assistants.value.singleOrNull { it.id == owner } ?: return
        if (!service.enabled || service.busy || owner in service.grants) return
        change(service, service.updated(grants = service.grants + (owner to McpGrant(assistant.createdAt)), event = "已授权「${assistant.title}」，每次调用仍需确认。"))
    }

    fun revoke(service: McpDeviceService, owner: String) {
        val grant = service.grants[owner] ?: return
        while (true) {
            val current = find(service.installation.id) ?: return
            if (current.grants[owner] !== grant) return
            if (change(current, current.updated(grants = current.grants - owner, event = "已撤销该好友的调用权限。"))) {
                current.invocation?.takeIf { it.owner == owner }?.let { requestStop(current.installation, it) }
                return
            }
        }
    }

    fun stop(service: McpDeviceService) {
        while (true) {
            val current = find(service.installation.id) ?: return
            if (!current.enabled && !current.running) return
            val event = if (current.running) "已禁用并撤权，正在请求终止。已发生的操作无法撤回。" else "已停用，全部授权已撤销。"
            if (change(current, current.updated(catalog = emptyList(), grants = emptyMap(), event = event))) {
                current.invocation?.let { requestStop(current.installation, it) }
                return
            }
        }
    }

    private fun requestStop(item: McpInstallation, active: McpInvocation, cancelled: Boolean = false) {
        scope.launch {
            try {
                send(item.target, item.request("stop") { put("run", active.run) }) {
                    val service = find(item.id)
                    service?.invocation === active || (cancelled && service?.installation === item)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                state.update { list -> list.map { if (it.invocation !== active) it else it.updated(event = "未确认远端停止。请稍后核对设备。") } }
            }
        }
    }

    fun remove(service: McpDeviceService, remote: Boolean) {
        if (service.busy || service.enabled || !change(service, service.updated(busy = true))) return
        val item = service.installation
        scope.launch {
            try {
                if (remote) check(send(item.target, item.request("remove"))["removed"] == JsonPrimitive(true))
                persist(item.id, null)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { finish(item, mcpDeviceMessage(error)) }
        }
    }

    /** The caller supplies the executing assistant, never the current selection in the UI. */
    fun toolsFor(owner: String): List<AgentTool> = services.value.flatMap { service ->
        val grant = service.grants[owner] ?: return@flatMap emptyList()
        service.catalog.map { tool ->
            val item = service.installation
            sshMcpTool(item, tool) { args -> call(item, owner, grant, tool, args) }
        }
    }

    private suspend fun call(item: McpInstallation, owner: String, grant: McpGrant, tool: SshTool, args: JsonObject): ToolExecutionResult {
        val before = find(item.id) ?: return mcpDenied()
        if (before.busy || !before.permits(owner, grant, tool)) return mcpDenied()
        val active = McpInvocation(owner, newId())
        if (!change(before, before.updated(invocation = active, busy = true))) return mcpDenied()
        val descriptor = tool.descriptor
        var event = "调用结果未确认，请先核对设备再决定是否重试。"
        return try {
            val response = send(item.target, item.request("call") {
                put("run", active.run); put("tool", descriptor.remoteName); put("arguments", args)
                put("schema", descriptor.inputSchema); put("description", tool.description)
            }) {
                val assistant = repo.getConversation(owner)
                val current = find(item.id)
                assistant?.isAssistant == true && assistant.createdAt == grant.createdAt &&
                    current != null && current.invocation === active && current.permits(owner, grant, tool)
            }
            if (find(item.id)?.grants?.get(owner) !== grant) return mcpUnknown()
            val receipt = mcpReceipt(item.pkg, descriptor.remoteName, response)
            event = if (receipt.status == ToolOutcomeStatus.SUCCEEDED) "调用完成：${descriptor.remoteName}" else "工具返回错误：${descriptor.remoteName}"
            receipt
        } catch (cancel: CancellationException) {
            requestStop(item, active, cancelled = true)
            throw cancel
        } catch (error: Exception) {
            event = mcpDeviceMessage(error)
            if (error is McpDeviceFailure && error.code in setOf("target", "revoked", "input", "changed")) mcpDenied() else mcpUnknown()
        } finally { finish(item, event) }
    }
}

private fun newId() = UUID.randomUUID().toString().replace("-", "")

private fun McpInstallation.request(action: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("action", action); put("id", id); put("package", pkg); put("revision", version); put("entry", entry)
    if (action == "list" || action == "call") putJsonArray("args") { args.forEach { add(it) } }
    fields()
}
