package com.henry.dalapp.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.utf8Size
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 按供应商类型分派到各自的协议适配器；HTTP / SSE / 日志由 [ProviderTransport] 统一处理。 */
class DirectLlmClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) : LlmAdapter {

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        internal fun adapterFor(provider: ProviderType): ProviderAdapter = when (provider) {
            ProviderType.OPENAI_COMPATIBLE -> OpenAiChatAdapter
            ProviderType.OPENAI_RESPONSES -> OpenAiResponsesAdapter
            ProviderType.ANTHROPIC -> AnthropicAdapter
            ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> GoogleGeminiAdapter
        }
    }

    private val transport = ProviderTransport(httpClient)

    override suspend fun streamChat(
        request: LlmChatRequest,
        onDraft: (StreamDraft) -> Unit,
    ): LlmChatResult = withContext(Dispatchers.IO) {
        assertVisionForRequest(request)
        val adapter = adapterFor(request.preset.provider)
        val body = adapter.buildBody(request).toString()
        checkRequestSize(body.utf8Size())
        transport.stream(request, adapter.httpRequest(request, body), body, adapter.newAccumulator(request), onDraft)
    }

    internal fun assertVisionForRequest(request: LlmChatRequest) {
        if (request.preset.supportsVision) return
        val lastUser = request.messages.lastOrNull { it.role == MessageRole.USER } ?: return
        if (lastUser.attachments.any { it.kind == AttachmentKind.IMAGE }) {
            throw IllegalStateException(ProviderMessages.visionDisabled(request.preset.name))
        }
    }

    override suspend fun fetchModels(preset: ModelPreset): List<String> = withContext(Dispatchers.IO) {
        val bearer = preset.modelListAuth == ModelListAuth.BEARER || preset.provider.nativeModelListAuthLabel == null
        val base = preset.baseUrl.ifBlank { preset.provider.defaultBaseUrl }
        val url = when (preset.provider) {
            ProviderType.OPENAI_COMPATIBLE, ProviderType.OPENAI_RESPONSES -> "${ProviderEndpoints.openAiBase(base)}/models"
            ProviderType.ANTHROPIC -> AnthropicAdapter.modelListUrl(preset)
            // Bearer 中转按 OpenAI 形态暴露模型列表（/v1/models）；原生 Google 用 /v1beta/models。
            ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX ->
                if (bearer) "${ProviderEndpoints.openAiBase(base)}/models" else ProviderEndpoints.google(base, "models")
        }.toHttpUrl()

        val models = LinkedHashSet<String>()
        var pageUrl: HttpUrl? = url
        val seenCursors = HashSet<String>()
        while (pageUrl != null) {
            val builder = Request.Builder().url(pageUrl).get().header("Accept", "application/json")
            if (preset.provider == ProviderType.ANTHROPIC) builder.header("anthropic-version", AnthropicAdapter.API_VERSION)
            val httpRequest = (if (bearer) builder.bearerAuth(preset.apiKey) else builder.providerAuth(preset.provider, preset.apiKey)).build()
            val page = httpClient.newCall(httpRequest).execute().use { resp ->
                val bodyText = resp.body.string()
                if (!resp.isSuccessful) {
                    throw IOException(ProviderMessages.modelListFailure(resp.code, RequestRedactor.redactUrl(httpRequest.url.toString()), bodyText))
                }
                parseModelListPage(bodyText)
            }
            models += page.ids
            // 只有 Anthropic 官方格式带 has_more；游标优先 last_id，部分网关只回 has_more 时取本页最后一个 id。
            val cursor = page.nextCursor
            pageUrl = when {
                cursor == null -> null
                !seenCursors.add(cursor) -> throw IOException(ProviderMessages.modelListPagingStuck(cursor))
                else -> url.newBuilder().setQueryParameter("after_id", cursor).build()
            }
        }
        models.sorted().ifEmpty { throw IOException(ProviderMessages.EMPTY_MODEL_LIST) }
    }

    internal class ModelListPage(val ids: List<String>, val nextCursor: String?)

    internal fun parseModelListPage(bodyText: String): ModelListPage {
        val root = AgentJson.parseToJsonElement(bodyText).jsonObject
        val ids = ArrayList<String>()
        val data = root["data"].arr()
        data?.forEach { elem -> elem.obj()?.get("id").str()?.takeIf { it.isNotBlank() }?.let(ids::add) }
        root["models"].arr()?.forEach { elem ->
            val obj = elem.obj() ?: return@forEach
            val id = obj["id"].str() ?: obj["name"].str()?.removePrefix("models/")
            if (!id.isNullOrBlank()) ids.add(id)
        }
        val hasMore = (root["has_more"] as? JsonPrimitive)?.booleanOrNull == true
        val cursor = if (hasMore) root["last_id"].str()?.takeIf { it.isNotBlank() } ?: data?.lastOrNull()?.obj()?.get("id").str() else null
        return ModelListPage(ids, cursor)
    }
}
