package com.henry.dalapp.feature.settings

import android.app.Application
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
import com.henry.dalapp.agent.imageModelListBase
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
    app: Application,
) : ViewModel() {
    private val _testDraw = MutableStateFlow<TestDraw>(TestDraw.Idle)
    val testDraw: StateFlow<TestDraw> = _testDraw.asStateFlow()
    private val _models = MutableStateFlow<ModelFetch>(ModelFetch.Idle)
    val models: StateFlow<ModelFetch> = _models.asStateFlow()
    private val cacheDir = app.cacheDir
    private var drawJob: Job? = null
    private var modelsJob: Job? = null

    fun draw(config: ImageGenConfig, prompt: String) {
        if (_testDraw.value == TestDraw.Running) return
        drawJob?.cancel()
        _testDraw.value = TestDraw.Running
        drawJob = viewModelScope.launch {
            try {
                imageGen.withPreview(config, ImageGenRequest(prompt = prompt), cacheDir) { result ->
                    _testDraw.value = TestDraw.Done(result.attachments, result.revisedPrompt)
                    awaitCancellation()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _testDraw.value = TestDraw.Failed((e as? ImageServiceFailure)?.message ?: "请检查网络、绘图设置和设备存储。")
            }
        }
    }

    /** Returns normalized candidate pixels while the shared preview owns the temporary files. */
    suspend fun drawPortrait(config: ImageGenConfig, request: ImageGenRequest): List<ByteArray> {
        var candidates = emptyList<ByteArray>()
        imageGen.withPreview(config, request, cacheDir) { result ->
            candidates = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                result.attachments.map { attachment ->
                    java.io.File(attachment.localPath).inputStream().use { com.henry.dalapp.media.preparePortrait(it) }
                }
            }
        }
        return candidates
    }

    fun cancelDraw() {
        drawJob?.cancel()
        _testDraw.value = TestDraw.Idle
    }

    fun dismissResult() = cancelDraw()

    /** 拉取接口提供的模型 ID；只支持有标准模型列表的渠道。 */
    fun fetchModels(config: ImageGenConfig) {
        val type = when (config.provider) {
            ImageGenProvider.GPT_RESPONSES, ImageGenProvider.OPENAI -> ProviderType.OPENAI_COMPATIBLE
            ImageGenProvider.GEMINI -> ProviderType.GOOGLE
            else -> return
        }
        modelsJob?.cancel()
        _models.value = ModelFetch.Loading
        modelsJob = viewModelScope.launch {
            val result = try {
                val preset = ModelPreset(
                    name = config.provider.labelZh,
                    provider = type,
                    baseUrl = config.imageModelListBase(),
                    apiKey = config.apiKey.trim(),
                    modelListAuth = if (type == ProviderType.GOOGLE) ModelListAuth.NATIVE else ModelListAuth.BEARER,
                )
                ModelFetch.Loaded(config.provider, llm.fetchModels(preset, exactApiBase = true))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ModelFetch.Failed((e as? ModelListException)?.message ?: "请检查模型服务配置和网络连接。")
            }
            currentCoroutineContext().ensureActive()
            _models.value = result
        }
    }

    fun closeModels() {
        modelsJob?.cancel()
        modelsJob = null
        _models.value = ModelFetch.Idle
    }
}
