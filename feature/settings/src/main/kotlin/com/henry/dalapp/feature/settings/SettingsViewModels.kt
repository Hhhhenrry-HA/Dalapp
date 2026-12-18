package com.henry.dalapp.feature.settings
import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.session.GenerationState
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.SkillCatalog
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.RestoreIncompleteException
import com.henry.dalapp.storage.UsageOverview
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


/** 各页面只提交自己的字段，在写入时合并到最新偏好。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class AppSettingsViewModel(
    private val repo: DalappRepository,
    settingsState: SettingsState,
    private val messages: UiMessages,
) : ViewModel() {
    val settings: StateFlow<AppSettings> = settingsState.settings

    fun retryProviderSettings() = repo.preferences.retryProviderSettings()

    fun updateWebSearch(change: (WebSearchConfig) -> WebSearchConfig) =
        update { it.copy(webSearch = change(it.webSearch)) }

    fun updateImageGeneration(change: (ImageGenConfig) -> ImageGenConfig) =
        update { it.copy(imageGen = change(it.imageGen)) }

    suspend fun updateDeliverResponse(change: (DeliverResponseConfig) -> DeliverResponseConfig) =
        repo.preferences.update { it.copy(deliverResponse = change(it.deliverResponse)) }

    fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            try {
                repo.preferences.update(transform)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                messages.toast("未能保存设置，请重试。")
            }
        }
    }
}

/** 用量与请求日志。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class DiagnosticsViewModel(
    private val repo: DalappRepository,
    private val messages: UiMessages,
) : ViewModel() {
    val logs: StateFlow<List<RequestLogEntry>> =
        repo.observeRequestLogs().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val usage: StateFlow<UsageOverview> =
        repo.observeUsageOverview().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UsageOverview(0, 0, 0, 0, 0))

    fun clearLogs() {
        viewModelScope.launch {
            repo.clearRequestLogs()
            messages.toast("已清空请求日志")
        }
    }
}

/** 备份与恢复。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class BackupViewModel(
    private val repo: DalappRepository,
    private val contentResolver: ContentResolver,
    private val skills: SkillCatalog,
    private val generation: GenerationState,
    private val messages: UiMessages,
) : ViewModel() {
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun export(uri: Uri, includeSecrets: Boolean) {
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val out = contentResolver.openOutputStream(uri, "wt") ?: throw IllegalStateException("无法写入所选位置")
                    out.use { repo.backupManager.export(it, includeSecrets) }
                }
                messages.toast("备份完成：${summary.conversations} 个对话、${summary.attachments} 个附件")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.error("备份失败：${e.message ?: "未知错误"}")
            } finally {
                _busy.value = false
            }
        }
    }

    fun import(uri: Uri) {
        if (_busy.value) return
        val release = generation.tryAcquireBackupRestore() ?: run {
            messages.toast("请等当前聊天操作结束后再恢复备份")
            return
        }
        _busy.value = true
        viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选文件")
                    input.use { repo.backupManager.import(it) }
                }
                skills.refresh()
                val secretNote = if (summary.includeSecrets) "" else "（仅保留服务地址未变的凭据）"
                messages.toast("已恢复 ${summary.conversations} 个对话$secretNote")
            } catch (e: CancellationException) {
                throw e
            } catch (e: RestoreIncompleteException) {
                messages.error("恢复中断且未能完全撤回，部分附件、记忆、技能或设置可能已被备份内容替换：${e.message ?: "未知错误"}")
            } catch (e: Exception) {
                messages.error("恢复失败，现有数据未改动：${e.message ?: "未知错误"}")
            }
        }.invokeOnCompletion {
            release()
            _busy.value = false
        }
    }
}
