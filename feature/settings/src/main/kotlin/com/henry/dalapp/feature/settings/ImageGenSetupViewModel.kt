package com.henry.dalapp.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ImageGenClient
import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.ImageGenRequest
import com.henry.dalapp.agent.ImageServiceFailure
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ModelListAuth
import com.henry.dalapp.agent.ModelListException
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderType
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 试画状态只活在设置页里；离开页面即删除试画图片。 */
sealed interface TestDraw {
    data object Idle : TestDraw
    data object Running : TestDraw
    data class Done(val images: List<MessageAttachment>, val note: String) : TestDraw
    data class Failed(val reason: String) : TestDraw
}

sealed interface ModelFetch {
    data object Idle : ModelFetch
    data object Loading : ModelFetch
    data class Loaded(val provider: ImageGenProvider, val models: List<String>) : ModelFetch
    data class Failed(val reason: String) : ModelFetch
}

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class ImageGenSetupViewModel(
    private val imageGen: ImageGenClient,
    private val llm: DirectLlmClient,
) : ViewModel() {
    private val _testDraw = MutableStateFlow<TestDraw>(TestDraw.Idle)
    val testDraw: StateFlow<TestDraw> = _testDraw.asStateFlow()
    private val _models = MutableStateFlow<ModelFetch>(ModelFetch.Idle)
    val models: StateFlow<ModelFetch> = _models.asStateFlow()
    private var drawJob: Job? = null

    fun draw(config: ImageGenConfig, prompt: String) {
        if (drawJob?.isActive == true) return
        discardTestImages()
        _testDraw.value = TestDraw.Running
        drawJob = viewModelScope.launch {
            _testDraw.value = try {
                val result = imageGen.generate(config, ImageGenRequest(prompt = prompt))
                TestDraw.Done(result.attachments, result.revisedPrompt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TestDraw.Failed((e as? ImageServiceFailure)?.message ?: "请检查网络、绘图设置和设备存储。")
            }
        }
    }

    fun cancelDraw() {
        drawJob?.cancel()
        _testDraw.value = TestDraw.Idle
    }

    fun dismissResult() {
        discardTestImages()
        _testDraw.value = TestDraw.Idle
    }

    /** 拉取接口提供的模型 ID；只支持有标准模型列表的渠道。 */
    fun fetchModels(config: ImageGenConfig) {
        val type = when (config.provider) {
            ImageGenProvider.GPT_RESPONSES, ImageGenProvider.OPENAI -> ProviderType.OPENAI_COMPATIBLE
            ImageGenProvider.GEMINI -> ProviderType.GOOGLE
            else -> return
        }
        _models.value = ModelFetch.Loading
        viewModelScope.launch {
            _models.value = try {
                val preset = ModelPreset(
                    name = config.provider.labelZh,
                    provider = type,
                    baseUrl = config.baseUrl.trim().ifBlank { config.provider.defaultBaseUrl },
                    apiKey = config.apiKey.trim(),
                    // 绘图请求按各协议原生鉴权，模型列表保持一致。
                    modelListAuth = if (type == ProviderType.GOOGLE) ModelListAuth.NATIVE else ModelListAuth.BEARER,
                )
                ModelFetch.Loaded(config.provider, llm.fetchModels(preset))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ModelFetch.Failed((e as? ModelListException)?.message ?: "请检查模型服务配置和网络连接。")
            }
        }
    }

    fun closeModels() {
        _models.value = ModelFetch.Idle
    }

    private fun discardTestImages() {
        val done = _testDraw.value as? TestDraw.Done ?: return
        val files = done.images.map { File(it.localPath) }
        viewModelScope.launch(Dispatchers.IO) { files.forEach(File::delete) }
    }

    override fun onCleared() {
        // viewModelScope 已取消，直接同步删除少量试画文件。
        (_testDraw.value as? TestDraw.Done)?.images?.forEach { File(it.localPath).delete() }
    }
}
