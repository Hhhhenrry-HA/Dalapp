package com.henry.dalapp.feature.remote

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.dsh.DshModelRef
import com.henry.dalapp.dsh.DshQuestionAnswer
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 远程模式的页面入口。状态与连接由进程级的 [RemoteHub] 持有，离开页面不断开；
 * 这里只把界面操作转给它。
 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class RemoteViewModel(
    private val hub: RemoteHub,
    store: RemoteConnectionStore,
) : ViewModel() {
    /** null 表示本机模式。 */
    val state: StateFlow<RemoteConnectionState?> = hub.state

    val connections: StateFlow<List<RemoteConnection>> =
        store.connections.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _connecting = MutableStateFlow(false)
    val connecting: StateFlow<Boolean> = _connecting.asStateFlow()

    /** 登录并保存；成功回调 [onDone]，失败把原因交给 [onError]。 */
    fun addConnection(name: String, loginUrl: String, onError: (String) -> Unit, onDone: () -> Unit) {
        if (_connecting.value) return
        _connecting.value = true
        viewModelScope.launch {
            val error = hub.addConnection(name, loginUrl)
            _connecting.value = false
            if (error == null) onDone() else onError(error)
        }
    }

    fun select(connectionId: String?) = hub.select(connectionId)
    fun rename(connectionId: String, name: String) = hub.rename(connectionId, name)
    fun delete(connectionId: String) = hub.delete(connectionId)

    fun openSession(sessionId: String) = hub.openSession(sessionId)
    fun newSession() = hub.newSession()
    fun refreshSessions() = hub.refreshSessions()

    fun send(text: String) = hub.send(text)
    fun retrySend(requestId: String) = hub.retrySend(requestId)
    fun discardSend(requestId: String) = hub.discardSend(requestId)
    fun stop() = hub.stop()
    fun selectModel(model: DshModelRef) = hub.selectModel(model)
    fun loadOlder() = hub.loadOlder()
    fun answerApproval(eventId: String, allow: Boolean) = hub.answerApproval(eventId, allow)
    fun answerQuestions(eventId: String, answers: List<DshQuestionAnswer>) = hub.answerQuestions(eventId, answers)
}
