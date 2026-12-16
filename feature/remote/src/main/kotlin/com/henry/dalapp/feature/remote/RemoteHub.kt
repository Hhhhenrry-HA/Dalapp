package com.henry.dalapp.feature.remote

import android.os.Build
import com.henry.dalapp.dsh.DshDeviceInfo
import com.henry.dalapp.dsh.DshEndpoint
import com.henry.dalapp.dsh.DshEventsState
import com.henry.dalapp.dsh.DshHttp
import com.henry.dalapp.dsh.DshHttpException
import com.henry.dalapp.dsh.DshLink
import com.henry.dalapp.dsh.DshLinkStatus
import com.henry.dalapp.dsh.DshModelCatalog
import com.henry.dalapp.dsh.DshModelRef
import com.henry.dalapp.dsh.DshPending
import com.henry.dalapp.dsh.DshQuestionAnswer
import com.henry.dalapp.dsh.DshRemoteException
import com.henry.dalapp.dsh.DshSessionSummary
import com.henry.dalapp.dsh.DshTranscript
import com.henry.dalapp.dsh.DshTranscriptView
import com.henry.dalapp.dsh.approvalAnswer
import com.henry.dalapp.dsh.promptUntilAccepted
import com.henry.dalapp.dsh.questionsAnswer
import com.henry.dalapp.dsh.reduce
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.Locale
import java.util.UUID

/** 侧栏里的一个远程会话。 */
data class RemoteSessionItem(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val running: Boolean,
    /** 有等待手机回答的审批或提问。 */
    val needsAttention: Boolean,
)

/** 还没出现在记录里的一条发送。 */
data class OutgoingMessage(val requestId: String, val text: String, val failed: String? = null)

/** 当前打开的远程会话。 */
data class RemoteChatState(
    val sessionId: String,
    val transcript: DshTranscriptView = DshTranscriptView.EMPTY,
    val outgoing: List<OutgoingMessage> = emptyList(),
    val loadingOlder: Boolean = false,
    /** 打不开（例如会话已在电脑上删除）。 */
    val error: String? = null,
)

/** 当前远程连接的整体状态。 */
data class RemoteConnectionState(
    val connection: RemoteConnection,
    val status: DshLinkStatus = DshLinkStatus.Connecting,
    /** `session/list` 的最近一次结果；排序与运行标记由 [sessions] 结合实时事件派生。 */
    val summaries: List<DshSessionSummary> = emptyList(),
    val sessionsLoaded: Boolean = false,
    val events: DshEventsState = DshEventsState(),
    val catalog: DshModelCatalog? = null,
    val chat: RemoteChatState? = null,
) {
    val sessions: List<RemoteSessionItem> by lazy { summaries.toItems(events) }

    /** 当前打开的会话正在等待手机回答的请求。 */
    val chatPending: List<DshPending> by lazy {
        val sid = chat?.sessionId ?: return@lazy emptyList()
        events.pending.filter { it.sessionId == sid }
    }

    /** 当前会话是否在运行（以实时事件为准）。 */
    val chatRunning: Boolean by lazy {
        val sid = chat?.sessionId ?: return@lazy false
        events.running[sid] ?: summaries.firstOrNull { it.sessionId == sid }?.running ?: false
    }
}

/**
 * 远程模式的运行时所有者（进程级单例）。
 *
 * - 只连当前选中的那台远程 AI；切回本机或换一台时断开旧连接。
 * - `$events` 在连接期间一直订阅，审批与提问不论在看哪个会话都能收到。
 * - 只跟随当前打开的那个会话；切走只是停止跟随，远程任务照常执行（只有「停止」才取消）。
 * - 会话内容的唯一事实来源是远程电脑，这里只是内存中的视图，不落盘。
 */
class RemoteHub(
    private val store: RemoteConnectionStore,
    private val client: OkHttpClient,
    private val messages: UiMessages,
    private val appScope: CoroutineScope,
) {
    private val _state = MutableStateFlow<RemoteConnectionState?>(null)
    /** null 表示本机模式。 */
    val state: StateFlow<RemoteConnectionState?> = _state.asStateFlow()

    private var active: ActiveLink? = null

    /** 意外错误不让进程崩溃：显示出来，连接保持。 */
    private val failures = CoroutineExceptionHandler { _, e -> messages.toast(RemoteCopy.failure(e)) }

    /** 只在这个单线程上改 [active] 与跟随状态，避免竞态。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val serial = Dispatchers.Default.limitedParallelism(1) + failures

    /**
     * 用 `dsh web` 打印的登录地址登录并保存，然后切换到这台。
     * @return 失败时给用户看的原因；成功为 null。
     */
    suspend fun addConnection(name: String, loginUrl: String): String? {
        val (endpoint, token) = DshEndpoint.parseLoginUrl(loginUrl) ?: return RemoteCopy.BAD_LOGIN_URL
        val credential = try {
            withContext(Dispatchers.IO) {
                DshHttp(client, endpoint).loginWithToken(token, DshDeviceInfo(model = Build.MODEL, platformVersion = Build.VERSION.RELEASE))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return RemoteCopy.loginFailure(e)
        }
        val id = store.upsert(name.trim().ifBlank { endpoint.root.substringAfter("://") }, endpoint, credential) { UUID.randomUUID().toString() }
        store.setActive(id)
        return null
    }

    /** 切换模式：null 为本机。 */
    fun select(connectionId: String?) {
        appScope.launch(serial) { store.setActive(connectionId) }
    }

    fun rename(connectionId: String, name: String) {
        if (name.isBlank()) return
        appScope.launch(serial) { store.rename(connectionId, name.trim()) }
    }

    fun delete(connectionId: String) {
        appScope.launch(serial) { store.delete(connectionId) }
    }

    init {
        appScope.launch(serial) {
            combine(store.activeId, store.connections) { id, list -> id to list.firstOrNull { it.id == id } }
                .collect { (id, connection) -> apply(id, connection) }
        }
    }

    /** 跟随所选连接：换台或重新登录（地址/凭据变化）时重连；只改名则原地更新。 */
    private suspend fun apply(id: String?, connection: RemoteConnection?) {
        val current = active
        if (connection == null) {
            current?.close()
            active = null
            _state.value = null
            if (id != null) store.setActive(null) // 选中的连接已被删除
            return
        }
        if (current != null && current.connection.id == connection.id &&
            current.connection.endpoint == connection.endpoint && current.connection.credential == connection.credential
        ) {
            _state.update { s -> s?.copy(connection = s.connection.copy(name = connection.name)) }
            return
        }
        current?.close()
        active = ActiveLink(connection).also { it.start() }
    }

    fun openSession(sessionId: String) = onActive { it.follow(sessionId) }

    fun newSession() = onActive { link ->
        val created = runCatching { link.link.rpc.createSession() }
        created.onSuccess { id ->
            link.follow(id)
            link.refreshSessions()
        }.onFailure { messages.toast(RemoteCopy.failure(it)) }
    }

    fun send(text: String) = onActive { it.send(text) }

    fun retrySend(requestId: String) = onActive { it.retrySend(requestId) }

    fun discardSend(requestId: String) = onActive { it.discardSend(requestId) }

    fun stop() = onActive { link ->
        val sid = link.currentSessionId ?: return@onActive
        runCatching { link.link.rpc.cancel(sid) }.onFailure { messages.toast(RemoteCopy.failure(it)) }
    }

    fun selectModel(model: DshModelRef) = onActive { it.selectModel(model) }

    fun loadOlder() = onActive { it.loadOlder() }

    fun answerApproval(eventId: String, allow: Boolean) = onActive { it.answer(eventId, approvalAnswer(allow)) }

    fun answerQuestions(eventId: String, answers: List<DshQuestionAnswer>) =
        onActive { it.answer(eventId, questionsAnswer(answers)) }

    fun refreshSessions() = onActive { it.refreshSessions() }

    private fun onActive(block: suspend (ActiveLink) -> Unit) {
        appScope.launch(serial) { active?.let { block(it) } }
    }

    /** 一台远程 AI 的一次连接期。关闭后所有协程随之取消。 */
    private inner class ActiveLink(val connection: RemoteConnection) {
        val link = DshLink(client, connection.endpoint, connection.credential)
        private val scope = CoroutineScope(SupervisorJob() + serial)
        private val sessionListRefresh = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

        var currentSessionId: String? = null
            private set
        private var followJob: Job? = null
        private var transcript = DshTranscript()

        private fun update(change: (RemoteConnectionState) -> RemoteConnectionState) {
            _state.update { s -> if (s?.connection?.id == connection.id) change(s) else s }
        }

        private fun updateChat(sessionId: String, change: (RemoteChatState) -> RemoteChatState) = update { s ->
            if (s.chat?.sessionId == sessionId) s.copy(chat = change(s.chat)) else s
        }

        fun start() {
            _state.value = RemoteConnectionState(connection)
            scope.launch { link.status.collect { st -> update { it.copy(status = st) } } }
            scope.launch {
                val locale = Locale.getDefault().toLanguageTag()
                try {
                    link.events().collect { frame ->
                        val obj = frame as? JsonObject ?: return@collect
                        update { it.copy(events = it.events.reduce(obj, locale)) }
                        // 重连后、会话开始或结束时（标题也在这时定下）刷新列表
                        val type = (obj["type"] as? JsonPrimitive)?.content
                        val event = (obj["event"] as? JsonPrimitive)?.content
                        if (type == "ready" || event == "api-session/status") sessionListRefresh.tryEmit(Unit)
                    }
                } catch (e: DshHttpException) {
                    // 凭据失效：状态已是 Unauthorized，界面提示重新登录
                }
            }
            @OptIn(FlowPreview::class)
            scope.launch { sessionListRefresh.debounce(400).collect { refreshSessions() } }
            scope.launch { loadCatalog() }
            scope.launch {
                refreshSessions()
                connection.lastSessionId?.let { follow(it) }
            }
        }

        suspend fun refreshSessions() {
            val list = runCatching { withContext(Dispatchers.IO) { link.rpc.listSessions() } }.getOrElse {
                if (it is CancellationException) throw it
                return
            }
            update { s -> s.copy(summaries = list, sessionsLoaded = true) }
        }

        private suspend fun loadCatalog() {
            val catalog = runCatching { withContext(Dispatchers.IO) { link.rpc.modelCatalog() } }.getOrNull() ?: return
            update { it.copy(catalog = catalog) }
        }

        fun follow(sessionId: String) {
            if (currentSessionId == sessionId && followJob?.isActive == true) return
            followJob?.cancel()
            currentSessionId = sessionId
            transcript = DshTranscript()
            val own = transcript
            update { it.copy(chat = RemoteChatState(sessionId)) }
            appScope.launch { store.rememberSession(connection.id, sessionId) }
            followJob = scope.launch {
                try {
                    link.follow(sessionId).collect { frame ->
                        val obj = frame as? JsonObject ?: return@collect
                        if (own.apply(obj)) publish(sessionId, own)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DshRemoteException) {
                    updateChat(sessionId) { it.copy(error = RemoteCopy.sessionUnavailable(e)) }
                } catch (e: DshHttpException) {
                    // 凭据失效：状态已经是 Unauthorized，界面提示重新登录
                }
            }
        }

        private fun publish(sessionId: String, own: DshTranscript) {
            val view = own.view()
            updateChat(sessionId) { chat ->
                chat.copy(
                    transcript = view,
                    // 已出现在记录里的发送不再单独显示
                    outgoing = chat.outgoing.filterNot { it.requestId in view.seenRequestIds },
                )
            }
        }

        fun send(text: String) {
            val sessionId = currentSessionId ?: return
            val outgoing = OutgoingMessage(UUID.randomUUID().toString(), text)
            updateChat(sessionId) { it.copy(outgoing = it.outgoing + outgoing) }
            deliver(sessionId, outgoing)
        }

        fun retrySend(requestId: String) {
            val sessionId = currentSessionId ?: return
            val target = _state.value?.chat?.outgoing?.firstOrNull { it.requestId == requestId } ?: return
            updateChat(sessionId) { c -> c.copy(outgoing = c.outgoing.map { if (it.requestId == requestId) it.copy(failed = null) else it }) }
            deliver(sessionId, target.copy(failed = null))
        }

        fun discardSend(requestId: String) {
            val sessionId = currentSessionId ?: return
            updateChat(sessionId) { c -> c.copy(outgoing = c.outgoing.filterNot { it.requestId == requestId }) }
        }

        /** 直到对方确认收下为止；网络问题用同一个 requestId 重试，不会发出两条。 */
        private fun deliver(sessionId: String, message: OutgoingMessage) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { link.rpc.promptUntilAccepted(sessionId, message.text, message.requestId) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    updateChat(sessionId) { c ->
                        c.copy(outgoing = c.outgoing.map { if (it.requestId == message.requestId) it.copy(failed = RemoteCopy.failure(e)) else it })
                    }
                }
            }
        }

        suspend fun selectModel(model: DshModelRef) {
            val sessionId = currentSessionId ?: return
            runCatching { withContext(Dispatchers.IO) { link.rpc.selectModel(sessionId, model) } }
                .onSuccess {
                    transcript.setNextModel(model)
                    publish(sessionId, transcript)
                }
                .onFailure { messages.toast(RemoteCopy.failure(it)) }
        }

        suspend fun loadOlder() {
            val sessionId = currentSessionId ?: return
            val own = transcript
            val chat = _state.value?.chat ?: return
            if (chat.loadingOlder || !chat.transcript.hasOlder) return
            val before = own.oldestSeq ?: return
            updateChat(sessionId) { it.copy(loadingOlder = true) }
            val page = runCatching { withContext(Dispatchers.IO) { link.rpc.historyPage(sessionId, before, OLDER_PAGE_MESSAGES) } }
            page.onSuccess { if (transcript === own) own.prepend(it) }
                .onFailure { messages.toast(RemoteCopy.failure(it)) }
            updateChat(sessionId) { it.copy(loadingOlder = false) }
            if (transcript === own) publish(sessionId, own)
        }

        suspend fun answer(eventId: String, value: JsonElement) {
            val clientId = _state.value?.events?.clientId ?: return
            runCatching { withContext(Dispatchers.IO) { link.rpc.answerEvent(clientId, eventId, value) } }
                .onSuccess {
                    // 服务端随后会发 cancel；先在本地收起，避免重复点击
                    update { s -> s.copy(events = s.events.copy(pending = s.events.pending.filterNot { it.eventId == eventId })) }
                }
                .onFailure { messages.toast(RemoteCopy.failure(it)) }
        }

        fun close() {
            scope.cancel()
            link.close()
        }
    }

    private companion object {
        const val OLDER_PAGE_MESSAGES = 30
    }
}

/** 会话列表：等待回答的置顶，其余按更新时间倒序；运行状态以 `$events` 的实时值为准。 */
internal fun List<DshSessionSummary>.toItems(events: DshEventsState): List<RemoteSessionItem> {
    val attention = events.pending.mapTo(HashSet(), DshPending::sessionId)
    return filterNot { it.blank && it.sessionId !in attention }
        .map {
            RemoteSessionItem(
                id = it.sessionId,
                title = it.title?.takeIf(String::isNotBlank) ?: RemoteCopy.UNTITLED,
                updatedAt = it.updatedAt,
                running = events.running[it.sessionId] ?: it.running,
                needsAttention = it.sessionId in attention,
            )
        }
        .sortedWith(compareByDescending<RemoteSessionItem> { it.needsAttention }.thenByDescending { it.updatedAt })
}

/** 远程模式里用户能看到的文案，集中在这里。 */
internal object RemoteCopy {
    const val UNTITLED = "新会话"
    const val BAD_LOGIN_URL = "这不是登录地址。请粘贴电脑上 dsh web 显示的、带 ?token= 的完整地址"

    fun loginFailure(e: Throwable): String = when {
        e is DshHttpException && (e.unauthorized || e.forbidden) -> "登录地址已失效。电脑上的服务重启后会换新地址，请重新复制"
        e is IOException -> "连不上这个地址。请确认手机和电脑在同一网络，且电脑上的服务正在运行"
        else -> failure(e)
    }

    fun failure(e: Throwable): String = when (e) {
        is DshHttpException -> if (e.unauthorized || e.forbidden) "登录已失效，请重新粘贴登录地址" else "远程 AI 返回错误（HTTP ${e.status}）"
        is DshRemoteException -> e.message.ifBlank { e.code }
        is IOException -> "连不上远程 AI，请检查网络"
        else -> e.message ?: "操作失败"
    }

    fun sessionUnavailable(e: DshRemoteException): String =
        if (e.code == "session/not-found") "这个会话已不存在" else "打不开这个会话：${e.message.ifBlank { e.code }}"
}
